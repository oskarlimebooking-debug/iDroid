// SPDX-License-Identifier: GPL-3.0-or-later

#include "pressure.h"

#include <fcntl.h>
#include <pthread.h>
#include <unistd.h>

#include <cstdio>
#include <cstring>
#include <ctime>

#include "log.h"
#include "shm.h"
#include "signals.h"

namespace idroid::pressure {
namespace {

struct State {
  std::atomic<uint32_t> level;
  std::atomic<int32_t> percent;
  std::atomic<uint32_t> seq;
};
State* g = nullptr;

// MemTotal and MemAvailable from /proc/meminfo, in kB; false where it cannot be read.
bool read_meminfo(uint64_t* total, uint64_t* avail) {
  int fd = open("/proc/meminfo", O_RDONLY | O_CLOEXEC);
  if (fd < 0) return false;
  char b[4096];
  ssize_t n = read(fd, b, sizeof b - 1);
  close(fd);
  if (n <= 0) return false;
  b[n] = 0;
  const char* t = strstr(b, "MemTotal:");
  const char* a = strstr(b, "MemAvailable:");
  if (!t || !a) return false;
  unsigned long long tv = 0, av = 0;
  if (sscanf(t, "MemTotal: %llu", &tv) != 1 || sscanf(a, "MemAvailable: %llu", &av) != 1 || !tv) return false;
  *total = tv, *avail = av;
  return true;
}

// The level for `avail` of `total` kB, from the level now. Warning below 15% available (at
// least 1.5 GB), critical below 7% (at least 700 MB): before the host's low-memory killer
// ends the whole system, its programs are asked to give back what they can, as XNU asks
// them before jetsam. A level is left only a quarter above where it was entered, so a
// reading about a threshold does not flap.
uint32_t level_for(uint64_t total, uint64_t avail, uint32_t now) {
  const uint64_t warn = total * 15 / 100 > 1536 * 1024 ? total * 15 / 100 : 1536 * 1024;
  const uint64_t crit = total * 7 / 100 > 700 * 1024 ? total * 7 / 100 : 700 * 1024;
  if (avail < crit) return kCritical;
  if (avail < warn) return now == kCritical && avail < crit + crit / 4 ? kCritical : kWarn;
  if (now != kNormal && avail < warn + warn / 4) return now == kCritical ? kWarn : now;
  return kNormal;
}

const char* name(uint32_t l) { return l == kCritical ? "critical" : l == kWarn ? "warning" : "normal"; }

void* reader(void*) {
  while (true) {
    uint64_t total, avail;
    if (!read_meminfo(&total, &avail)) {
      logf("ikernel: memory pressure: /proc/meminfo unreadable; iOS is told of none");
      return nullptr;
    }
    g->percent.store(static_cast<int32_t>(avail * 100 / total), std::memory_order_relaxed);
    uint32_t now = g->level.load(std::memory_order_relaxed);
    uint32_t next = level_for(total, avail, now);
    if (next != now) {
      g->level.store(next, std::memory_order_release);
      g->seq.fetch_add(1, std::memory_order_release);
      shm::wake_all(&g->seq);
      logf("ikernel: memory pressure: %s (%llu MB available of %llu)", name(next),
           (unsigned long long)(avail / 1024), (unsigned long long)(total / 1024));
    }
    struct timespec ts = {2, 0};
    nanosleep(&ts, nullptr);
  }
}

}  // namespace

void init() {
  if (!g) g = shm::make<State>();
  g->level.store(kNormal);
  g->percent.store(80);
}

void start_reader() {
  if (!g) return;
  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  pthread_attr_setstacksize(&attr, 64 * 1024);
  if (create_host_thread(&t, &attr, reader, nullptr) != 0) logf("ikernel: memory pressure: no reader thread");
  pthread_attr_destroy(&attr);
}

uint32_t level() { return g ? g->level.load(std::memory_order_acquire) : kNormal; }
int32_t percent_free() { return g ? g->percent.load(std::memory_order_relaxed) : 80; }
std::atomic<uint32_t>* changes() { return g ? &g->seq : nullptr; }

}  // namespace idroid::pressure
