// numa_rt: a small bare-metal runtime for benchmarks
//
// writing a benchmark:
//   int bench_main(unsigned tid) { ... } // runs on every thread. return 0 on success
// The runtime provides main() and __main(): every hart becomes one thread, tid 0 .. RT_THREADS-1
// (tid = chip * RT_CORES + hart), all threads start bench_main together, and the run passes
// only if every thread returns 0.
//
// memory:
//   rt_shared_alloc   visible to all threads. Every thread must make the same calls in the same
//                     order; each call then returns the same address on every thread. Not
//                     initialized: one thread fills it, then rt_barrier().
//   rt_private_alloc  this thread's own memory, always in local DRAM.
//   Stacks are only 32 KiB per hart (libgloss-htif), so keep arrays off the stack. Nothing may
//   live in the shared regions at load time: LOADMEM writes ELF sections into every chip's DRAM.
//
// Results are printed by thread 0 only, one line per record:
//   [BENCH] {"bench":"mybench","setup":"numa","chips":2,"cores":2,"threads":4,"phase":"compute","cycles":123,"ops":64}
//   [BENCH] {"bench":"mybench","setup":"numa","chips":2,"cores":2,"threads":4,"result":"pass"}
// Times are core cycles at 500 MHz (2 ns each).

#ifndef NUMA_RT_H
#define NUMA_RT_H

#include <stddef.h>
#include <stdint.h>

#ifndef RT_CORES_PER_CHIP
#error "RT_CORES_PER_CHIP is not set (CMake: NUMA_CORES_PER_CHIP, = NumaParams.coresPerChip)"
#endif
#ifndef RT_BENCH_NAME
#error "RT_BENCH_NAME is not set: build benchmarks with the CMake function add_numa_bench"
#endif

#if defined(RT_SETUP_SINGLE)
#define RT_SETUP_NAME   "single"
#define RT_CHIPS        1
#define RT_CORES        (2 * RT_CORES_PER_CHIP)
#define RT_SHARED_BASE  0x08C000000UL
#elif defined(RT_SETUP_NUMA)
#define RT_SETUP_NAME   "numa"
#define RT_CHIPS        2
#define RT_CORES        RT_CORES_PER_CHIP
#define RT_SHARED_BASE  0x100000000UL
#else
#error "build with -DRT_SETUP_SINGLE or -DRT_SETUP_NUMA (CMake: add_numa_bench)"
#endif

#define RT_THREADS        (RT_CHIPS * RT_CORES)
#define RT_SHARED_SIZE    (64UL << 20)
#define RT_PRIVATE_BASE   0x088000000UL
#define RT_PRIVATE_SIZE   (8UL << 20)
#define RT_LINE           64


static inline unsigned rt_chip(void) { // 0 on the single chip
    return (unsigned)*(volatile uint64_t *)0x2000UL;
}

static inline unsigned rt_hart(void) { // hart number within the chip
    uint64_t h;
    __asm__ volatile ("csrr %0, mhartid" : "=r"(h));
    return (unsigned)h;
}

static inline unsigned rt_tid(void) {
    return rt_chip() * RT_CORES + rt_hart();
}

// splits n items evenly over the threads: this thread gets [*lo, *hi).
static inline void rt_range(size_t n, unsigned tid, size_t *lo, size_t *hi) {
    *lo = n * tid / RT_THREADS;
    *hi = n * (tid + 1) / RT_THREADS;
}

// waits until all RT_THREADS threads have arrived
void rt_barrier(void);

void *rt_shared_alloc(size_t bytes); // 64-byte aligned
void *rt_private_alloc(size_t bytes); // 64-byte aligned

static inline uint64_t rt_cycles(void) {
    uint64_t c;
    __asm__ volatile ("rdcycle %0" : "=r"(c));
    return c;
}

// a timed section that covers all threads: both ends are barriers, thread 0 measures.
//   uint64_t t = rt_timer_start();  ... work ...  rt_report("phase", rt_timer_stop(t), ops);
uint64_t rt_timer_start(void);
uint64_t rt_timer_stop(uint64_t start);

// prints one [BENCH] record (thread 0 only; other threads return at once).
// ops is the number of operations the cycles cover (loop iterations, elements, ...), or 0.
void rt_report(const char *phase, uint64_t cycles, uint64_t ops);

// atops this chip's simulation with exit code 3 and a message
void rt_fail(const char *why) __attribute__((noreturn));

int bench_main(unsigned tid);

#endif