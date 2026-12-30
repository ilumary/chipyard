// coherence handoff latency: two threads pass a token back and forth through one cache line.
//
// The line holds a counter. Thread A waits until it is even and increments it, thread B waits
// until it is odd and increments it.
//
// Two pairs, the same in both setups (tid = chip * cores per chip + hart):
//   near  threads 0 and 1:              NUMA: two cores of chip 0, through their L2p
//                                       single: two cores, through the L2
//   far   threads 0 and RT_THREADS/2:   NUMA: one core on each compute chip, through the L3
//                                             on the memory chip, across the link both ways
//                                       single: two cores, through the L2 (the same as near)
// The line is in shared memory (the window in the NUMA setup). The other threads wait at the
// barrier that ends the timed section and do not touch the line.
//
// Records: phase "near" / "far", cycles for all handoffs, ops = number of handoffs.

#include "numa_rt.h"

#define WARMUP 8
#define ROUNDS 128

struct token {
	volatile uint64_t turn;
	uint64_t pad[RT_LINE / 8 - 1];
};

static void pingpong(struct token *t, unsigned tid, unsigned a, unsigned b, unsigned rounds) {
	if (tid != a && tid != b) {
		return;
	}
	uint64_t parity = tid == a ? 0 : 1;
	for (unsigned r = 0; r < rounds; r++) {
		uint64_t want = 2 * (uint64_t)r + parity;
		while (__atomic_load_n(&t->turn, __ATOMIC_ACQUIRE) != want) {
			// wait for the other thread
		}
		__atomic_store_n(&t->turn, want + 1, __ATOMIC_RELEASE);
	}
}

static int measure(struct token *t, unsigned tid, unsigned a, unsigned b, const char *phase) {
	if (tid == 0) {
		t->turn = 0;
	}
	rt_barrier();
	pingpong(t, tid, a, b, WARMUP);
	rt_barrier();
	if (tid == 0) {
		t->turn = 0;
	}
	uint64_t c = rt_timer_start();
	pingpong(t, tid, a, b, ROUNDS);
	c = rt_timer_stop(c);
	rt_report(phase, c, 2 * ROUNDS);
	return t->turn != 2 * ROUNDS;
}

int bench_main(unsigned tid) {
	struct token *t = rt_shared_alloc(sizeof *t);
	int errors = 0;
	errors += measure(t, tid, 0, 1, "near");
	errors += measure(t, tid, 0, RT_THREADS / 2, "far");
	return errors;
}