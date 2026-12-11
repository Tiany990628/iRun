// SPDX-License-Identifier: GPL-3.0-or-later

// The guest's network interfaces, synthesised in ikernel: lo0 and en0
// (currently disabled — see list() below; it returns no interfaces).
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
//
// DISABLED (0.3.4): the lo0/en0 data crashes configd at boot — configd
// SIGSEGVs (NULL+4 at 0x10002881c) three times, then SpringBoard and InputUI
// trap and launchd aborts, leaving the phone stuck at the Apple logo
// (logs irun-logs-20261211-103101). Returning no interfaces restores the
// 0.3.2 behaviour, which boots. Re-enable only once the bad field is
// identified (prime suspects: en0's flags lack IFF_UP/IFF_RUNNING, or en0
// has no MAC when the host picks a non-Ethernet interface).
inline int list(Iface* out, int max) {
  (void)out;
  (void)max;
  return 0;
}
}  // namespace irun::trap::netif
