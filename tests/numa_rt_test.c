// test of the benchmark runtime (numa_rt.h), for both setups:
//   make CONFIG=BenchSingleChipConfig run-binary BINARY=../../tests/build/numa_rt_test.single.riscv LOADMEM=1
//   make CONFIG=BenchNumaConfig run-binary BINARY=../../tests/build/numa_rt_test.numa.riscv LOADMEM=1
//
// checks that all threads start, see the same shared memory, wait for each other at barriers, and get working
// atomics and private memory. On the way it measures: one barrier, and atomic increments of one shared counter
// by all threads.

#include "numa_rt.h"

const char bench_name[] = "rt_test";

#define ROUNDS 32 // barrier rounds checked
#define BARRIERS 64 // barriers timed
#define INCS 64 // atomic increments per thread, timed

int bench_main(unsigned tid) {
    int errors = 0;

    volatile uint64_t *slots = rt_shared_alloc(RT_THREADS * RT_LINE);
    volatile uint64_t *counter = rt_shared_alloc(RT_LINE);
    volatile uint64_t *mine = rt_private_alloc(4096);

    // shared memory: each thread writes its own line, then everybody reads all lines.
    // A line in the NUMA window moves between the chips, so this also checks coherence.
    slots[tid * (RT_LINE / 8)] = 1000 + tid;
    if (tid == 0) {
        *counter = 0;
    }

    rt_barrier();

    for (unsigned t = 0; t < RT_THREADS; t++) {
        if (slots[t * (RT_LINE / 8)] != 1000 + t) {
            errors++;
        }
    }

    // Barrier: in each round every thread increments the counter once, so after the barrier it
    // must be exactly (round + 1) * RT_THREADS on every thread.
    for (unsigned r = 0; r < ROUNDS; r++) {
        __atomic_add_fetch(counter, 1, __ATOMIC_RELAXED);
        rt_barrier();
        if (*counter != (uint64_t)(r + 1) * RT_THREADS) {
            errors++;
            }
        rt_barrier(); // nobody increments for the next round before everybody has checked
    }

    // Private memory: a pattern only this thread writes.
    for (unsigned i = 0; i < 4096 / 8; i++) {
        mine[i] = ((uint64_t)tid << 32) | i;
    }
    for (unsigned i = 0; i < 4096 / 8; i++) {
        if (mine[i] != (((uint64_t)tid << 32) | i)) {
            errors++;
        }
    }

    // Cost of one barrier.
    uint64_t t = rt_timer_start();
    for (unsigned i = 0; i < BARRIERS; i++) {
        rt_barrier();
    }
    rt_report("barrier", rt_timer_stop(t), BARRIERS);

    // Cost of contended atomics: all threads increment the same counter.
    if (tid == 0) {
        *counter = 0;
    }
    t = rt_timer_start();
    for (unsigned i = 0; i < INCS; i++) {
        __atomic_add_fetch(counter, 1, __ATOMIC_RELAXED);
    }
    uint64_t cycles = rt_timer_stop(t);
    rt_report("atomic_inc", cycles, (uint64_t)INCS * RT_THREADS);
    
    if (*counter != (uint64_t)INCS * RT_THREADS) {
        errors++;
    }

    return errors;
}