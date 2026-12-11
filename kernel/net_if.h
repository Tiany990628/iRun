// SPDX-License-Identifier: GPL-3.0-or-later

// The guest's network interfaces, synthesised in ikernel: lo0 and en0.
//
// The flags and the enumeration format match upstream PR #235
// (tiann/iDroid#235, "bridge Android Wi-Fi state to iOS en0", a contributor
// PR tested to boot configd without crashes): en0's flags are the real
// interface flags XNU reports, not the NECP COPY_INTERFACE value
// (kernel/bsd_net.cpp still reports 0x1400 there — a different API).
// en0's address comes from the host's own interfaces: the address the host
// itself uses to reach the network. Where the host has no outward address,
// en0 is still listed, but with no address — as on a phone with no network.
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

// Interface flags (Darwin net/if.h), as upstream PR #235 reports them.
// The old en0 value 0x1400 (IFF_OACTIVE|IFF_LINK0, neither up nor running)
// is not a state XNU ever reports for en0: an interface with an IP address
// that claims to be down. configd crashed on that data (SIGSEGV NULL+4 at
// 0x10002881c, 3x at boot in 0.3.3) — see kernel/bsd_sysctl.cpp.
inline constexpr uint32_t kLoIndex = 1;
inline constexpr uint32_t kEnIndex = 4;  // as in kernel/bsd_net.cpp
inline constexpr uint32_t kLoMtu = 16384;
inline constexpr uint32_t kEnMtu = 1500;
inline constexpr uint32_t kLoFlags = 0x8049;  // UP|LOOPBACK|RUNNING|MULTICAST
// en0 up (has an address): UP|BROADCAST|NOTRAILERS|RUNNING|SIMPLEX|MULTICAST.
inline constexpr uint32_t kEnFlagsUp = 0x8863;
// en0 down (no address): BROADCAST|NOTRAILERS|SIMPLEX|MULTICAST.
inline constexpr uint32_t kEnFlagsDown = 0x8822;
// en0's MAC when the host has none to give: a fixed locally-administered
// unicast address, upstream PR #235's kEn0Mac. en0 always has a MAC; an
// IFT_ETHER interface with no link-layer address is not a state configd
// handles.
inline constexpr uint8_t kEn0MacFallback[6] = {0x02, 0xd2, 0x7a, 0x00, 0x00, 0x01};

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
  Iface lo{"lo0", kLoIndex, kLoFlags, kLoMtu,
           htonl(INADDR_LOOPBACK), htonl(0xff000000), true, {}, false};
  Iface en{"en0", kEnIndex, kEnFlagsDown, kEnMtu, 0, 0, false, {}, false};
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
  // en0's flags follow whether it has an address, and it always has a MAC.
  en.flags = en.has_addr ? kEnFlagsUp : kEnFlagsDown;
  if (!en.has_mac) {
    memcpy(en.mac, kEn0MacFallback, 6);
    en.has_mac = true;
  }
  int n = 0;
  if (max > n) out[n++] = lo;
  if (max > n) out[n++] = en;
  return n;
}

}  // namespace irun::trap::netif
