// Back-invalidation test for TLLogNumaSingleHostConfig
//
// The memory chip's L3 has only 16 lines: 2 ways x 8 sets. Lines 512 B apart fall into the same
// L3 set, so after two of them every further one forces the L3 to evict one. The L3 is inclusive,
// so before it can evict a line it must take it back from the compute chip: it probes the L2p,
// the L2p probes the D$, and the dirty data travels back up (ProbeAckData at every level).
//
// The L2p (16 KiB, 64 sets) and the D$ (32 KiB, 64 sets) put these lines into different sets of
// their own, so they would keep all of them: every line they lose here, the L3 took back.

#include <stdint.h>
#include <stdio.h>

#define WINDOW ((volatile uint64_t *)0x100000000UL)  // the coherent window (memory chip's DRAM)
#define STRIDE (512 / sizeof(uint64_t))              // 512 B apart: same L3 set
#define LINES  8                                     // 8 lines into one 2-way set
#define ROUNDS 2

int main(void)
{
  int errors = 0;

  for (uint64_t r = 0; r < ROUNDS; r++) {
    // Write: each line becomes dirty in the D$. From the third line on, the L3 has to take
    // an older one back (with its dirty data) to make room.
    for (uint64_t i = 0; i < LINES; i++)
      WINDOW[i * STRIDE] = (r << 12) | i;

    // Read back: most lines are no longer in the D$, so the values must come from the L3/DRAM.
    for (uint64_t i = 0; i < LINES; i++) {
      uint64_t v = WINDOW[i * STRIDE];
      if (v != ((r << 12) | i)) {
        printf("round %lu, line %lu: got 0x%lx, expected 0x%lx\n", r, i, v, (r << 12) | i);
        errors++;
      }
    }
  }

  printf("numa_evict: %d errors\n", errors);
  return errors;
}