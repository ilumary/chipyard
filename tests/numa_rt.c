#include "numa_rt.h"

#include <stdio.h>
#include <stdlib.h>

#define RT_MAGIC          0x4e554d4152543031ULL   // "NUMART01"
#define RT_CTRL_BYTES     4096
#define RT_START_TIMEOUT  2000000UL

// runtime state at the start of the shared region, one cache line per field
struct rt_line { volatile uint32_t v; uint32_t pad[RT_LINE / 4 - 1]; };
struct rt_ctrl {
  volatile uint64_t magic;      // RT_MAGIC once thread 0 has initialized the rest
  uint64_t pad[RT_LINE / 8 - 1];
  struct rt_line arrived;       // threads that have started (except thread 0)
  struct rt_line go;            // set by thread 0 when all have started
  struct rt_line count;         // barrier: threads arrived in the current round
  struct rt_line sense;         // barrier: flips when a round completes
  struct rt_line errors;        // threads whose bench_main failed
};
#define CTRL ((struct rt_ctrl *)RT_SHARED_BASE)

// per hart, in local memory
static unsigned  barrier_sense[RT_CORES];
static uintptr_t shared_next[RT_CORES];
static uintptr_t private_next[RT_CORES];

static void park(void) __attribute__((noreturn));
static void park(void) {
    for (;;) { __asm__ volatile ("wfi"); }
}

void rt_fail(const char *why) {
    if (rt_tid() == 0) {
        printf("[BENCH] {\"bench\":\"%s\",\"setup\":\"%s\",\"result\":\"fail\",\"why\":\"%s\"}\n", RT_BENCH_NAME, RT_SETUP_NAME, why);
    }
    exit(3);
}

void rt_barrier(void) {
    unsigned h = rt_hart();
    unsigned s = barrier_sense[h] ^ 1;
    barrier_sense[h] = s;
    if (__atomic_add_fetch(&CTRL->count.v, 1, __ATOMIC_ACQ_REL) == RT_THREADS) {
        __atomic_store_n(&CTRL->count.v, 0, __ATOMIC_RELAXED);
        __atomic_store_n(&CTRL->sense.v, s, __ATOMIC_RELEASE);
    } else {
        while (__atomic_load_n(&CTRL->sense.v, __ATOMIC_ACQUIRE) != s)
            ;
    }
}

static void *bump(uintptr_t *next, uintptr_t end, size_t bytes, const char *what) {
    uintptr_t p = (*next + RT_LINE - 1) & ~(uintptr_t)(RT_LINE - 1);
    if (bytes > end - p) {
        rt_fail(what);
    }
    *next = p + bytes;
    return (void *)p;
}

void *rt_shared_alloc(size_t bytes) {
    return bump(&shared_next[rt_hart()], RT_SHARED_BASE + RT_SHARED_SIZE, bytes, "shared memory exhausted");
}

void *rt_private_alloc(size_t bytes) {
    unsigned h = rt_hart();
    return bump(&private_next[h], RT_PRIVATE_BASE + (h + 1) * RT_PRIVATE_SIZE, bytes, "private memory exhausted");
}

uint64_t rt_timer_start(void) {
    rt_barrier();
    return rt_cycles();
}

uint64_t rt_timer_stop(uint64_t start) {
    rt_barrier();
    return rt_cycles() - start;
}

#ifdef RT_BENCH_PART
#define RT_PART_FIELD "\"part\":\"" RT_BENCH_PART "\","
#else
#define RT_PART_FIELD ""
#endif

#define RT_RECORD "[BENCH] {\"bench\":\"%s\"," RT_PART_FIELD "\"setup\":\"%s\",\"chips\":%d,\"cores\":%d,\"threads\":%d,"

void rt_report(const char *phase, uint64_t cycles, uint64_t ops) {
    if (rt_tid() != 0) { return; }
    printf(RT_RECORD "\"phase\":\"%s\",\"cycles\":%lu,\"ops\":%lu}\n",
        RT_BENCH_NAME, RT_SETUP_NAME, RT_CHIPS, RT_CORES, RT_THREADS,
        phase, (unsigned long)cycles, (unsigned long)ops);
}

static int run(void) {
    unsigned hart = rt_hart();
    if (hart >= RT_CORES || rt_chip() >= RT_CHIPS) {
        park(); // more harts or chips than this binary was built for
    }
    unsigned tid = rt_tid();

    shared_next[hart] = RT_SHARED_BASE + RT_CTRL_BYTES;
    private_next[hart] = RT_PRIVATE_BASE + hart * RT_PRIVATE_SIZE;

    // Start: thread 0 initializes the runtime state, waits until every other thread has
    // announced itself (so a config with too few cores fails instead of hanging), then lets
    // all of them go at once.
    if (tid == 0) {
        CTRL->arrived.v = 0;
        CTRL->go.v = 0;
        CTRL->count.v = 0;
        CTRL->sense.v = 0;
        CTRL->errors.v = 0;
        __atomic_store_n(&CTRL->magic, RT_MAGIC, __ATOMIC_RELEASE);
        uint64_t t0 = rt_cycles();
        while (__atomic_load_n(&CTRL->arrived.v, __ATOMIC_ACQUIRE) != RT_THREADS - 1) {
            if (rt_cycles() - t0 > RT_START_TIMEOUT) {
                rt_fail("not all threads started: does the config have the cores this binary expects?");
            }
        }
        __atomic_store_n(&CTRL->go.v, 1, __ATOMIC_RELEASE);
    } else {
        while (__atomic_load_n(&CTRL->magic, __ATOMIC_ACQUIRE) != RT_MAGIC)
            ;
        __atomic_add_fetch(&CTRL->arrived.v, 1, __ATOMIC_ACQ_REL);
        while (__atomic_load_n(&CTRL->go.v, __ATOMIC_ACQUIRE) == 0)
            ;
    }

    int failed = bench_main(tid) != 0;
    if (failed) {
        __atomic_add_fetch(&CTRL->errors.v, 1, __ATOMIC_ACQ_REL);
    }
    rt_barrier();                   // everybody is done
    unsigned errors = __atomic_load_n(&CTRL->errors.v, __ATOMIC_ACQUIRE);

    if (tid == 0) {
        printf(RT_RECORD "\"result\":\"%s\",\"total_cycles\":%lu}\n",
           RT_BENCH_NAME, RT_SETUP_NAME, RT_CHIPS, RT_CORES, RT_THREADS, errors ? "fail" : "pass",
           (unsigned long)rt_cycles());
        __atomic_store_n(&CTRL->magic, 0, __ATOMIC_RELEASE);  // a later run must not see it
    }
    return errors != 0;
}

// hart 0 of each chip: its return value is the chip's exit code
int main(void) {
    return run();
}

// every other hart
void __main(void) {
    run();
    park();
}