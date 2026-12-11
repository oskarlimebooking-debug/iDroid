// SPDX-License-Identifier: GPL-3.0-or-later

// Guest threads: pthreads (bsdthread_create/terminate) and the workqueue
// (workq_kernreturn), each a host thread running guest code natively.
#pragma once
#include <cstdint>
#include <ucontext.h>

#include "trap.h"

namespace idroid::threads {

struct GuestRegs {
  uint64_t x[8];
  uint64_t sp, pc, x18;
};

// Values from bsdthread_register.
struct Registration {
  uint64_t thread_start, wqthread, pthread_size;
  uint32_t tsd_offset;
  uint32_t mach_thread_self_offset;  // the kernel stores the thread port in this TSD slot
};
extern Registration g_reg;

// Starts a host thread that enters guest code with these registers; `qos`, a THREAD_QOS_*
// class the new thread starts at (0: the creating thread's, which a host thread inherits).
void spawn(const GuestRegs& r, uint32_t thread_port, uint32_t qos = 0);

// --qos-priority: each host thread's priority follows its guest thread's QoS class, as XNU
// schedules a thread by its class: background work gives way to what draws. Off, every guest
// thread runs at the host's default priority.
extern bool g_qos_priority;
// The THREAD_QOS_* class (1 maintenance ... 6 user interactive) of a pthread priority; 0
// where it has none.
uint32_t qos_of_priority(uint64_t pp);
// Gives this host thread the priority of QoS class `qos` (with --qos-priority).
void set_qos(uint32_t qos);

trap::Sys bsdthread_create(trap::Ctx& c, const uint64_t* a);
trap::Sys bsdthread_terminate(trap::Ctx& c, const uint64_t* a);
trap::Sys workq_kernreturn(trap::Ctx& c, const uint64_t* a);

// In a new process (fork) or after exec: forget the workqueue and workers of
// the old image (their host threads are gone).
void reset_after_fork();
// exec: other guest threads of the process end.
void kill_others();

// The workqueue kqueue has deliverable events: make sure a worker will collect them.
void kevent_request(bool manager);
// A workloop has events or a thread request: make sure a thread will serve it.
void workloop_request(uint64_t id, int32_t qos);

}  // namespace idroid::threads
