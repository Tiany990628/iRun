// SPDX-License-Identifier: GPL-3.0-or-later

// Loopback needs no external network. Pass a port to also fetch a local HTTP test page.
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <net/if_dl.h>
#include <poll.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/event.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/sockio.h>
#include <sys/sysctl.h>
#include <sys/time.h>
#include <unistd.h>

enum { ip_out_if = 0x25e0 };  // Darwin private IP_OUT_IF

// <net/route.h> is not in the iOS SDK: the two route-sysctl numbers this
// test needs, from Darwin's public net/route.h (ABI constants). struct
// if_msghdr2 comes from the SDK's <net/if.h> instead.
// The sizes and offsets below are what the kernel must emit: if_msghdr2 is
// 160 bytes (if_data64 at 32), if_msghdr 112 (if_data at 16).
enum { net_rt_iflist2 = 6, rtm_ifinfo2 = 18 };
_Static_assert(sizeof(struct if_msghdr2) == 160, "if_msghdr2 layout");
_Static_assert(sizeof(struct if_msghdr) == 112, "if_msghdr layout");
_Static_assert(sizeof(struct if_data64) == 128, "if_data64 layout");
_Static_assert(sizeof(struct if_data) == 96, "if_data layout");
_Static_assert(offsetof(struct if_data64, ifi_addrlen) == 3, "if_data64 addrlen");
_Static_assert(offsetof(struct if_data64, ifi_hdrlen) == 4, "if_data64 hdrlen");
_Static_assert(offsetof(struct if_data64, ifi_mtu) == 8, "if_data64 mtu");
_Static_assert(offsetof(struct if_data, ifi_addrlen) == 3, "if_data addrlen");
_Static_assert(offsetof(struct if_data, ifi_hdrlen) == 4, "if_data hdrlen");
_Static_assert(offsetof(struct if_data, ifi_mtu) == 8, "if_data mtu");

static int datagram(struct sockaddr* addr);
static int sockopts_and_close_reuse(void);
static int listener(void);
static int http(int port);
static int ifaddrs_check(void);

int main(int argc, char** argv) {
  struct sockaddr_in v4 = {.sin_len = sizeof v4, .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
  struct sockaddr_in6 v6 = {.sin6_len = sizeof v6, .sin6_family = AF_INET6, .sin6_addr = IN6ADDR_LOOPBACK_INIT};
  int bad = datagram((struct sockaddr*)&v4) | datagram((struct sockaddr*)&v6) | sockopts_and_close_reuse() |
            listener() | ifaddrs_check();
  if (argc == 2) bad |= http(atoi(argv[1]));
  puts(bad ? "FAILED" : "done");
  return bad;
}

static int sockopts_and_close_reuse(void) {
  int fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
  if (fd < 0) return 1;
  // Dirty padding in Darwin struct timeval must not fail setsockopt(SO_RCVTIMEO) on Linux.
  struct timeval tv;
  memset(&tv, 0xaa, sizeof tv);
  tv.tv_sec = 1;
  tv.tv_usec = 250000;
  if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv) != 0) return 1;
  struct timeval got = {0, 0};
  socklen_t len = sizeof got;
  // (Linux keeps the timeout in ticks, rounded up: 252 ms at 250 Hz.)
  if (getsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &got, &len) != 0 || len != sizeof got ||
      got.tv_sec != 1 || got.tv_usec < 250000 || got.tv_usec >= 260000) return 1;
  int nosig = 0;
  len = sizeof nosig;
  if (setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &nosig, sizeof nosig) != 0 ||
      getsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &nosig, &len) != 0 || nosig != 1) return 1;
  // Closing an fd with a registered knote must drop it so a reused fd never fires the old knote.
  int kq = kqueue();
  if (kq < 0) return 1;
  struct kevent64_s ev = {.ident = (uint64_t)fd, .filter = EVFILT_WRITE, .flags = EV_ADD, .udata = 0xdeadbeef};
  if (kevent64(kq, &ev, 1, NULL, 0, 0, NULL) != 0) return 1;
  close(fd);
  if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &nosig, &len) == 0 || errno != EBADF) return 1;
  int reused = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
  if (reused < 0) return 1;
  struct timespec zero = {0, 50000000};
  int n = kevent64(kq, NULL, 0, &ev, 1, 0, &zero);
  close(reused);
  close(kq);
  if (n != 0) return 1;
  return 0;
}

// A listening socket takes a connection from this device: readable once one waits, and the
// connection has the listener's O_NONBLOCK and the peer's address in Darwin's layout.
static int listener(void) {
  int ls = socket(AF_INET, SOCK_STREAM, 0);
  struct sockaddr_in addr = {.sin_len = sizeof addr, .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_ANY)};
  socklen_t size = sizeof addr;
  if (ls < 0 || fcntl(ls, F_SETFL, O_NONBLOCK) || bind(ls, (struct sockaddr*)&addr, size) || listen(ls, 4) ||
      getsockname(ls, (struct sockaddr*)&addr, &size)) { perror("listen"); return 1; }
  struct sockaddr_storage from;
  socklen_t len = sizeof from;
  if (accept(ls, (struct sockaddr*)&from, &len) != -1 || errno != EWOULDBLOCK) { perror("accept, nothing waiting"); return 1; }
  int kq = kqueue();
  struct kevent64_s ev = {.ident = ls, .filter = EVFILT_READ, .flags = EV_ADD};
  struct timespec none = {0, 50000000}, wait = {3, 0};
  if (kevent64(kq, &ev, 1, &ev, 1, 0, &none) != 0) { printf("TCP listen: readable with nothing waiting\n"); return 1; }
  int c = socket(AF_INET, SOCK_STREAM, 0);
  addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  if (c < 0 || connect(c, (struct sockaddr*)&addr, sizeof addr)) { perror("connect"); return 1; }
  if (kevent64(kq, NULL, 0, &ev, 1, 0, &wait) != 1 || ev.filter != EVFILT_READ || ev.data < 1) {
    printf("TCP listen: not readable with a connection waiting\n");
    return 1;
  }
  len = sizeof from;
  int s = accept(ls, (struct sockaddr*)&from, &len);
  struct sockaddr_in* peer = (struct sockaddr_in*)&from;
  if (s < 0 || len != sizeof *peer || peer->sin_len != sizeof *peer || peer->sin_family != AF_INET ||
      peer->sin_addr.s_addr != htonl(INADDR_LOOPBACK) || !(fcntl(s, F_GETFL) & O_NONBLOCK)) {
    printf("TCP listen: accept %d len %u family %u\n", s, len, peer->sin_family);
    return 1;
  }
  char buf[8];
  struct pollfd p = {s, POLLIN, 0};
  int bad = write(c, "ping", 4) != 4 || poll(&p, 1, 2000) != 1 || read(s, buf, sizeof buf) != 4 || memcmp(buf, "ping", 4);
  printf("TCP listen: %s\n", bad ? "failed" : "ok");
  close(s);
  close(c);
  close(ls);
  close(kq);
  return bad;
}

static int datagram(struct sockaddr* addr) {
  int fd = socket(addr->sa_family, SOCK_DGRAM, IPPROTO_UDP);
  socklen_t size = addr->sa_len;
  if (fd < 0 || bind(fd, addr, size) || getsockname(fd, addr, &size)) { perror("bind"); return 1; }
  if (addr->sa_family == AF_INET) {
    int index = -1, tos = 0x20, actual = 0;
    socklen_t n = sizeof index;
    if (getsockopt(fd, IPPROTO_IP, ip_out_if, &index, &n) || index ||
        setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, sizeof tos) ||
        getsockopt(fd, IPPROTO_IP, IP_TOS, &actual, &n) || actual != tos) return 1;
  }
  char buf[16];
  struct sockaddr_storage from;
  socklen_t len = sizeof from;
  struct pollfd p = {fd, POLLIN, 0};
  int bad = sendto(fd, "ping", 4, 0, addr, size) != 4 || poll(&p, 1, 2000) != 1 ||
            recvfrom(fd, buf, sizeof buf, 0, (struct sockaddr*)&from, &len) != 4 ||
            memcmp(buf, "ping", 4) || len != size || memcmp(&from, addr, len);
  printf("UDP family %u: %s\n", addr->sa_family, bad ? "failed" : "ok");
  close(fd);
  return bad;
}

// Interface enumeration: getifaddrs() (sysctl NET_RT_IFLIST2), SIOCGIFCONF
// and the SIOCGIF* ioctls must all report lo0 and en0, the interfaces NECP
// already knows.
static int ifaddrs_check(void) {
  int bad = 0;
  struct ifaddrs* list = NULL;
  if (getifaddrs(&list) != 0) { perror("getifaddrs"); return 1; }
  int lo = 0, en = 0;
  for (struct ifaddrs* i = list; i; i = i->ifa_next) {
    if (!strcmp(i->ifa_name, "lo0")) {
      lo = 1;
      if ((i->ifa_flags & (IFF_UP | IFF_LOOPBACK | IFF_RUNNING)) !=
          (IFF_UP | IFF_LOOPBACK | IFF_RUNNING)) bad = 1;
      if (i->ifa_addr && i->ifa_addr->sa_family == AF_INET) {
        struct sockaddr_in* sin = (struct sockaddr_in*)i->ifa_addr;
        if (sin->sin_addr.s_addr != htonl(INADDR_LOOPBACK)) bad = 1;
      }
    }
    if (!strcmp(i->ifa_name, "en0")) en = 1;
  }
  freeifaddrs(list);
  if (!lo || !en) {
    printf("Interfaces: getifaddrs missing lo0=%d en0=%d\n", lo, en);
    return 1;
  }
  int fd = socket(AF_INET, SOCK_DGRAM, 0);
  if (fd < 0) return 1;
  // SIOCGIFCONF lists lo0's address.
  char buf[512];
  struct ifconf conf = {.ifc_len = sizeof buf, .ifc_buf = buf};
  if (ioctl(fd, SIOCGIFCONF, &conf) != 0) { perror("SIOCGIFCONF"); close(fd); return 1; }
  int lo_conf = 0;
  for (char* p = buf; p < buf + conf.ifc_len;) {
    struct ifreq* r = (struct ifreq*)p;
    if (r->ifr_addr.sa_len < 16 || p + sizeof(r->ifr_name) + r->ifr_addr.sa_len > buf + conf.ifc_len)
      break;
    if (!strcmp(r->ifr_name, "lo0") && r->ifr_addr.sa_family == AF_INET) {
      struct sockaddr_in* sin = (struct sockaddr_in*)&r->ifr_addr;
      if (sin->sin_addr.s_addr == htonl(INADDR_LOOPBACK)) lo_conf = 1;
    }
    p += sizeof(r->ifr_name) + r->ifr_addr.sa_len;
  }
  if (!lo_conf) bad = 1;
  // SIOCGIFFLAGS / SIOCGIFMTU on the two interfaces.
  struct ifreq req;
  memset(&req, 0, sizeof req);
  strcpy(req.ifr_name, "lo0");
  if (ioctl(fd, SIOCGIFFLAGS, &req) != 0 ||
      (req.ifr_flags & (IFF_UP | IFF_LOOPBACK | IFF_RUNNING)) !=
          (IFF_UP | IFF_LOOPBACK | IFF_RUNNING)) bad = 1;
  strcpy(req.ifr_name, "en0");
  if (ioctl(fd, SIOCGIFMTU, &req) != 0 || req.ifr_mtu != 1500) bad = 1;
  strcpy(req.ifr_name, "lo0");
  if (ioctl(fd, SIOCGIFMTU, &req) != 0 || req.ifr_mtu != 16384) bad = 1;
  // en0's address: the host's outward address, never loopback or zero.
  strcpy(req.ifr_name, "en0");
  if (ioctl(fd, SIOCGIFADDR, &req) != 0) bad = 1;
  else {
    struct sockaddr_in* sin = (struct sockaddr_in*)&req.ifr_addr;
    if (sin->sin_addr.s_addr == 0 || sin->sin_addr.s_addr == htonl(INADDR_LOOPBACK)) bad = 1;
  }
  close(fd);
  // sysctl NET_RT_IFLIST2, the records getifaddrs() itself parses.
  int mib[6] = {CTL_NET, PF_ROUTE, 0, 0, net_rt_iflist2, 0};
  size_t needed = 0;
  if (sysctl(mib, 6, NULL, &needed, NULL, 0) != 0) { perror("sysctl iflist2 size"); return 1; }
  char* b = malloc(needed);
  if (!b || sysctl(mib, 6, b, &needed, NULL, 0) != 0) {
    perror("sysctl iflist2");
    free(b);
    return 1;
  }
  int lo_rt = 0, en_rt = 0;
  for (char* p = b; p < b + needed;) {
    struct if_msghdr2* m = (struct if_msghdr2*)p;
    if (m->ifm_msglen == 0 || p + m->ifm_msglen > b + needed) break;
    if (m->ifm_type == rtm_ifinfo2) {
      struct sockaddr* sa = (struct sockaddr*)(m + 1);
      for (int bit = 0; bit < 8; ++bit) {
        if (!(m->ifm_addrs & (1 << bit))) continue;
        if (sa->sa_family == AF_LINK) {
          struct sockaddr_dl* sdl = (struct sockaddr_dl*)sa;
          if (sdl->sdl_nlen == 3 && !memcmp(sdl->sdl_data, "lo0", 3)) lo_rt = 1;
          if (sdl->sdl_nlen == 3 && !memcmp(sdl->sdl_data, "en0", 3)) en_rt = 1;
        }
        sa = (struct sockaddr*)((char*)sa + sa->sa_len);
      }
    }
    p += m->ifm_msglen;
  }
  free(b);
  if (!lo_rt || !en_rt) bad = 1;
  printf("Interfaces: %s\n", bad ? "failed" : "ok");
  return bad;
}

static int http(int port) {
  int fd = socket(AF_INET, SOCK_STREAM, 0);
  struct sockaddr_in addr = {.sin_len = sizeof addr, .sin_family = AF_INET, .sin_port = htons(port),
                             .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
  sa_endpoints_t ep = {.sae_dstaddr = (struct sockaddr*)&addr, .sae_dstaddrlen = sizeof addr};
  if (fd < 0 || fcntl(fd, F_SETFL, O_NONBLOCK)) return 1;
  // Network.framework registers the private EVFILT_SOCK before connecting.
  enum { sock_filter = -13, connected = 0x800, disconnected = 0x1000 };
  int kq = kqueue();
  struct kevent64_s ev = {.ident = fd, .filter = sock_filter, .flags = EV_ADD | EV_ONESHOT,
                          .fflags = connected | disconnected};
  if (kevent64(kq, &ev, 1, NULL, 0, 0, NULL)) return 1;
  if (connectx(fd, &ep, 0, 0, NULL, 0, NULL, NULL) && errno != EINPROGRESS) { perror("connectx"); return 1; }
  struct timespec timeout = {3, 0};
  struct kevent64_s read_event = {.ident = fd, .filter = EVFILT_READ, .flags = EV_ADD};
  if (kevent64(kq, &read_event, 1, &ev, 1, 0, &timeout) != 1 ||
      ev.filter != sock_filter || ev.fflags != connected) return 1;
  int error = -1;
  socklen_t len = sizeof error;
  struct pollfd p = {fd, POLLOUT, 0};
  if (poll(&p, 1, 3000) != 1 || getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &len) || error) return 1;
  int index = 0;
  if (getsockopt(fd, IPPROTO_IP, ip_out_if, &index, &len) || len != sizeof index || index != 4) return 1;
  const char request[] = "GET / HTTP/1.0\r\nHost: localhost\r\n\r\n";
  struct iovec parts[] = {{(void*)request, 4}, {(void*)(request + 4), sizeof request - 5}};
  struct msghdr msg = {.msg_iov = parts, .msg_iovlen = 2};
  if (sendmsg(fd, &msg, 0) != sizeof request - 1) return 1;
  char response[256] = {0};
  p.events = POLLIN;
  if (kevent64(kq, NULL, 0, &ev, 1, 0, &timeout) != 1 || ev.filter != EVFILT_READ) return 1;
  close(kq);
  size_t used = 0;
  while (used < 12) {
    if (poll(&p, 1, 3000) != 1) return 1;
    struct iovec dst = {response + used, sizeof response - 1 - used};
    struct msghdr reply = {.msg_iov = &dst, .msg_iovlen = 1};
    ssize_t n = recvmsg(fd, &reply, 0);
    if (n <= 0) return 1;
    used += n;
  }
  printf("HTTP: %.12s\n", response);
  close(fd);
  return strncmp(response, "HTTP/", 5) || strncmp(response + 9, "200", 3);
}
