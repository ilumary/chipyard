// Load latency of local and remote memory, for calibrating the chip-to-chip link
//
// Every load needs the result of the previous one, so loads never overlap: the time per load
// is the latency of one access. Times are core cycles (rdcycle); the chips run at 500 MHz,
// so one cycle is 2 ns. Only chip 0 measures; any other chip exits at once.
//
// What is measured:
//   local  L1 hit   64 lines, 64 B apart: they fit in the L1 (loop overhead + L1 hit).
//   local  L2 hit   64 lines, 4 KiB apart: all in one set of the L1 (64 sets, 8 ways), so they
//                   miss it, but spread over 16 sets of the L2 (1024 sets), where they fit.
//   remote L3 hit   the same in the window: misses the L1 and the L2p (64 sets, 4 ways), hits
//                   chip 2's L3. Remote minus local is the cost of crossing the link twice.
//   local  DRAM     1024 lines nothing has touched yet, in a scrambled order: every load misses
//   remote DRAM     every cache, and each line lands in an empty L2/L3 way, so no cache has to
//                   evict anything first. This is the idle memory latency that CXL latency
//                   measurements report, and the number the link is calibrated with.
//   With 64 lines in one 8-way set and random replacement, a line survives the 63 misses
//   until its next use with probability (7/8)^63 ~ 0.02%, so the "miss" patterns really miss.

#include <stdint.h>
#include <stdio.h>

#define CHIP_ID (*(volatile uint64_t *)0x2000UL)
#define LINE 64UL

#define LOCAL_WARM 0x084000000UL // local DRAM (0x8000_0000 + 256 MiB), 64 MiB in
#define LOCAL_COLD 0x085000000UL
#define REMOTE_WARM 0x101000000UL // shared window (0x1_0000_0000 + 256 MiB), 16 MiB in
#define REMOTE_COLD 0x102000000UL

#define LINES 64
#define WARMUP 2
#define PASSES 16
#define COLD_LINES 1024
#define COLD_STEP 389 // odd, so idx += COLD_STEP visits every cold line once

static inline uint64_t rdcycle(void) {
  uint64_t c;
  __asm__ volatile ("rdcycle %0" : "=r"(c));
  return c;
}

static uint64_t rng = 0x9e3779b97f4a7c15ULL;
static uint64_t rnd(void) { // xorshift64
  rng ^= rng << 13;
  rng ^= rng >> 7;
  rng ^= rng << 17;
  return rng;
}

// Link LINES lines, stride bytes apart from base, into one cycle in random order.
// Each line holds the address of the next one. Returns the first line.
static uintptr_t build(uintptr_t base, uintptr_t stride) {
    static unsigned order[LINES];
    for (unsigned i = 0; i < LINES; i++) {
        order[i] = i;
    }
    for (unsigned i = LINES - 1; i > 0; i--) { // Fisher-Yates shuffle
        unsigned j = rnd() % (i + 1);
        unsigned t = order[i]; order[i] = order[j]; order[j] = t;
    }
    for (unsigned i = 0; i < LINES; i++) {
        *(volatile uintptr_t *)(base + order[i] * stride) = base + order[(i + 1) % LINES] * stride;
    }
    return base + order[0] * stride;
}

// Follow the chain for n loads (a multiple of 8).
static uintptr_t chase(uintptr_t p, unsigned long n) {
    for (unsigned long i = 0; i < n; i += 8) {
        p = *(volatile uintptr_t *)p; p = *(volatile uintptr_t *)p;
        p = *(volatile uintptr_t *)p; p = *(volatile uintptr_t *)p;
        p = *(volatile uintptr_t *)p; p = *(volatile uintptr_t *)p;
        p = *(volatile uintptr_t *)p; p = *(volatile uintptr_t *)p;
    }
    return p;
}

static uintptr_t sink; // keeps the chains alive

// Warm pattern: cycles per load x 100
static unsigned long warm(uintptr_t base, uintptr_t stride) {
  uintptr_t p = build(base, stride);
  p = chase(p, WARMUP * LINES);
  uint64_t t0 = rdcycle();
  p = chase(p, PASSES * LINES);
  uint64_t t1 = rdcycle();
  sink ^= p;
  return (unsigned long)((t1 - t0) * 100 / (PASSES * LINES));
}

// Cold pattern: COLD_LINES loads to lines nothing has touched, cycles per load x 100.
// The loaded value is ANDed with zero in assembly and added to the next address, so each load
// depends on the previous one without the compiler being able to see that the value is 0.
static unsigned long cold(uintptr_t base) {
    uint64_t v = 0;
    unsigned long idx = 0;
    uint64_t t0 = rdcycle();
    for (unsigned long i = 0; i < COLD_LINES; i++) {
        uintptr_t a = base + idx * LINE + v;
        __asm__ volatile ("ld %0, 0(%1)\n\tand %0, %0, zero" : "=r"(v) : "r"(a) : "memory");
        idx = (idx + COLD_STEP) & (COLD_LINES - 1);
    }
    uint64_t t1 = rdcycle();
    sink ^= v;
    return (unsigned long)((t1 - t0) * 100 / COLD_LINES);
}

static void report(const char *what, unsigned long c100) {
    printf("numa_chase: %-16s %5lu.%02lu cycles/load\n", what, c100 / 100, c100 % 100);
}

int main(void) {
    if (CHIP_ID != 0) {
        return 0;
    }

    unsigned long local_dram = cold(LOCAL_COLD);
    unsigned long remote_dram = cold(REMOTE_COLD);
    unsigned long local_l1 = warm(LOCAL_WARM, LINE);
    unsigned long local_l2 = warm(LOCAL_WARM, 4096);
    unsigned long remote_l3 = warm(REMOTE_WARM, 4096);

    report("local  L1 hit", local_l1);
    report("local  L2 hit", local_l2);
    report("remote L3 hit", remote_l3);
    report("local  DRAM", local_dram);
    report("remote DRAM", remote_dram);

    unsigned long ratio100 = remote_dram * 100 / local_dram;
    unsigned long diff100 = remote_dram > local_dram ? remote_dram - local_dram : 0;
    printf("numa_chase: remote/local DRAM = %lu.%02lu, remote - local = %lu.%02lu cycles\n",
            ratio100 / 100, ratio100 % 100, diff100 / 100, diff100 % 100);
    return 0;
}