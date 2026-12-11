// SPDX-License-Identifier: GPL-3.0-or-later

// The guest's network interfaces, synthesised in ikernel: lo0 and en0.
//
// The names, indexes, flags and MTUs match what NECP COPY_INTERFACE
// (kernel/bsd_net.cpp) already reports for the same interfaces, so the three
// ways of asking — NECP, ioctl, sysctl — agree with each other. en0's
// address comes from the host's own interfaces: the address the host itself
// uses to reach the network. Where the host has no outward address, en0 is
// still listed, but with no address — as on a phone with no network.
//
// Interface names, indexes, flag values and struct layouts are ABI facts
// from Darwin's public headers (net/if.h, net/if_dl.h, net/route.h,
// sys/sockio.h), not copied code.
#pragma once

#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <netpacket/packet.h>
#include <sys/socket.h>

#include <cstdint>
#include <cstring>

namespace irun::trap::netif {

// Darwin IFF flags (net/if.h).
inline constexpr uint32_t kFlagUp = 0x1;
inline constexpr uint32_t kFlagBroadcast = 0x2;
inline constexpr uint32_t kFlagLoopback = 0x8;
inline constexpr uint32_t kFlagRunning = 0x40;

inline constexpr uint32_t kLoIndex = 1;
inline constexpr uint32_t kEnIndex = 4;  // as in kernel/bsd_net.cpp
inline constexpr uint32_t kLoMtu = 16384;
inline constexpr uint32_t kEnMtu = 1500;
// en0's flags as NECP COPY_INTERFACE reports them (IFF_OACTIVE|IFF_LINK0).
inline constexpr uint32_t kEnFlags = 0x1400;

struct Iface {
  const char* name;
  uint32_t index;
  uint32_t flags;
  uint32_t mtu;
  uint32_t addr;     // network byte order; 0 when the interface has none
  uint32_t netmask;  // network byte order
  bool has_addr;
  uint8_t mac[6];
  bool has_mac;
};

// Fills out with lo0 and en0 (up to max entries) and returns how many.
// The host lookup runs on every call: interfaces come and go, and the call
// is rare (an app enumerating interfaces, not a hot path).
inline int list(Iface* out, int max) {
  Iface lo{"lo0", kLoIndex, kFlagUp | kFlagLoopback | kFlagRunning, kLoMtu,
           htonl(INADDR_LOOPBACK), htonl(0xff000000), true, {}, false};
  Iface en{"en0", kEnIndex, kEnFlags, kEnMtu, 0, 0, false, {}, false};
  ifaddrs* addrs = nullptr;
  if (::getifaddrs(&addrs) == 0) {
    // en0's address: the first IPv4 address on an up, non-loopback host
    // interface, with that interface's netmask.
    const char* chosen = nullptr;
    for (ifaddrs* i = addrs; i; i = i->ifa_next) {
      if (!i->ifa_addr || i->ifa_addr->sa_family != AF_INET) continue;
      if ((i->ifa_flags & IFF_UP) == 0 || (i->ifa_flags & IFF_LOOPBACK)) continue;
      auto* sin = reinterpret_cast<sockaddr_in*>(i->ifa_addr);
      auto* mask = reinterpret_cast<sockaddr_in*>(i->ifa_netmask);
      en.addr = sin->sin_addr.s_addr;
      en.netmask = mask ? mask->sin_addr.s_addr : htonl(0xffffff00);
      en.has_addr = true;
      chosen = i->ifa_name;
      break;
    }
    // And that interface's link-layer address, for en0's sockaddr_dl.
    if (chosen) {
      for (ifaddrs* i = addrs; i; i = i->ifa_next) {
        if (!i->ifa_addr || i->ifa_addr->sa_family != AF_PACKET) continue;
        if (strcmp(i->ifa_name, chosen) != 0) continue;
        auto* ll = reinterpret_cast<sockaddr_ll*>(i->ifa_addr);
        if (ll->sll_halen == 6) {
          memcpy(en.mac, ll->sll_addr, 6);
          en.has_mac = true;
        }
        break;
      }
    }
    ::freeifaddrs(addrs);
  }
  int n = 0;
  if (max > n) out[n++] = lo;
  if (max > n) out[n++] = en;
  return n;
}

}  // namespace irun::trap::netif
