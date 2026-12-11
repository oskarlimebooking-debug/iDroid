// SPDX-License-Identifier: GPL-3.0-or-later

// Memory pressure, as XNU reports it to user space: a level (normal, warning, critical) that
// EVFILT_MEMORYSTATUS knotes hear change (libdispatch's memory-pressure sources: caches
// purged, malloc's zones relieved, an app's memory warning) and the free share that
// kern.memorystatus_level and memorystatus_get_level answer. Here it comes from the host's
// /proc/meminfo, which the first process reads; every process sees it in the arena.
#pragma once
#include <atomic>
#include <cstdint>

namespace idroid::pressure {

// NOTE_MEMORYSTATUS_PRESSURE_NORMAL, _WARN and _CRITICAL: the levels, as kevent's fflags.
inline constexpr uint32_t kNormal = 0x1, kWarn = 0x2, kCritical = 0x4;

// Before the first fork: the shared state, normal and 80% free until a reading says else.
void init();
// In the first process: the thread that reads the host's memory every 2 seconds.
void start_reader();
// The level now (kNormal, kWarn or kCritical) and the percentage of memory available.
uint32_t level();
int32_t percent_free();
// Changes whenever the level does: a futex word to wait on.
std::atomic<uint32_t>* changes();

}  // namespace idroid::pressure
