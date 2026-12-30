// STREAM memory bandwidth (after J. D. McCalpin's STREAM benchmark), on both placements:
//   shared   the arrays are in shared memory and every thread works on its own slice:
//            local DRAM in the single setup, the window on the memory chip in the NUMA setup
//   private  every thread has its own slice of each array in its private memory, which is
//            always local DRAM; in the NUMA setup this is the local bandwidth of the compute chips
//
// Kernels, per element, as in STREAM:
//   copy   c = a            2 arrays touched (16 bytes)
//   scale  b = s * c        2 arrays (16 bytes)
//   add    c = a + b        3 arrays (24 bytes)
//   triad  a = b + s * c    3 arrays (24 bytes)
// Each kernel runs STREAM_NTIMES times between barriers; as in STREAM, the first run is not
// counted and the fastest of the others is reported. The simulation is deterministic, so runs
// barely differ, and the default is 2: one warm-up run and one measured run. The results are
// checked at the end.
//
// Parts: one simulation per kernel and placement (CMake: add_numa_bench(stream PART ...)), so
// that the eight parts run in parallel. STREAM_KERNEL (COPY, SCALE, ADD or TRIAD) selects one
// kernel, STREAM_SHARED / STREAM_PRIVATE (default 1) the placements. Without STREAM_KERNEL,
// all four kernels run in turn, as in the original STREAM. Each kernel streams through arrays
// much larger than the caches, so it measures the same whether it runs alone or after another.
//
// Array size: STREAM wants each array several times larger than the last-level caches, so that
// it measures memory and not a cache. 3 arrays of 1 MiB = 3 MiB, against a 512 KiB L2 (local)
// or a 512 KiB L3 plus 16 KiB L2ps (window). Smaller values make the simulation faster but
// let the caches hold part of the arrays.
//
// Records: phase "<kernel>_<placement>" (e.g. "triad_shared"), cycles of the fastest run,
// ops = bytes moved (STREAM's count: bytes read + bytes written, all threads together).
// Bandwidth = ops / cycles bytes per cycle; at 500 MHz, x 0.5 for GB/s.
//
// Rocket's L1 handles one miss at a time, so a core's bandwidth is limited by memory latency
// rather than by the DRAM.

#include "numa_rt.h"

// Keep the loops as loops: GCC may otherwise turn copy and the zeroing into memcpy/memset calls,
// which in the size-optimized nano C library can be byte-by-byte loops.
#if defined(__GNUC__) && !defined(__clang__)
#pragma GCC optimize("no-tree-loop-distribute-patterns")
#endif

#ifndef STREAM_N
#define STREAM_N 131072 
#endif
#ifndef STREAM_NTIMES
#define STREAM_NTIMES 2
#endif
#ifndef STREAM_SHARED
#define STREAM_SHARED 1
#endif
#ifndef STREAM_PRIVATE
#define STREAM_PRIVATE 1
#endif
#define SCALAR 3.0

#if STREAM_N % (8 * RT_THREADS) != 0
#error "STREAM_N must be a multiple of 8 * RT_THREADS, so that no two slices share a cache line"
#endif
#if STREAM_NTIMES < 2
#error "STREAM_NTIMES must be at least 2: the first run is not counted"
#endif

enum {
	COPY,
	SCALE,
	ADD,
	TRIAD,
	KERNELS
};
static const char *const kernel_name[KERNELS] = {"copy", "scale", "add", "triad"};
static const unsigned arrays_touched[KERNELS] = {2, 2, 3, 3};

// switch different kernels on/off
#ifdef STREAM_KERNEL
#define KERNEL_ON(k) ((k) == STREAM_KERNEL)
#else
#define KERNEL_ON(k) 1
#endif

static void report(const char *kernel, const char *placement, uint64_t cycles, unsigned arrays) {
	char phase[32];
	unsigned n = 0;
	for (const char *s = kernel; *s && n < sizeof phase - 1; s++) {
		phase[n++] = *s;
	}
	if (n < sizeof phase - 1) {
		phase[n++] = '_';
	}
	for (const char *s = placement; *s && n < sizeof phase - 1; s++) {
		phase[n++] = *s;
	}
	phase[n] = 0;
	rt_report(phase, cycles, (uint64_t)arrays * sizeof(double) * STREAM_N);
}

static int stream(double *a, double *b, double *c, size_t n, const char *placement) {
	for (size_t i = 0; i < n; i++) {
		a[i] = 1.0;
		b[i] = 2.0;
		c[i] = 0.0;
	}

	uint64_t best[KERNELS];
	for (unsigned k = 0; k < KERNELS; k++) {
		best[k] = UINT64_MAX;
	}

	for (unsigned run = 0; run < STREAM_NTIMES; run++) {
		uint64_t t[KERNELS] = {0};

		if (KERNEL_ON(COPY)) {
			t[COPY] = rt_timer_start();
			for (size_t i = 0; i < n; i++) {
				c[i] = a[i];
			}
			t[COPY] = rt_timer_stop(t[COPY]);
		}

		if (KERNEL_ON(SCALE)) {
			t[SCALE] = rt_timer_start();
			for (size_t i = 0; i < n; i++) {
				b[i] = SCALAR * c[i];
			}
			t[SCALE] = rt_timer_stop(t[SCALE]);
		}

		if (KERNEL_ON(ADD)) {
			t[ADD] = rt_timer_start();
			for (size_t i = 0; i < n; i++) {
				c[i] = a[i] + b[i];
			}
			t[ADD] = rt_timer_stop(t[ADD]);
		}

		if (KERNEL_ON(TRIAD)) {
			t[TRIAD] = rt_timer_start();
			for (size_t i = 0; i < n; i++) {
				a[i] = b[i] + SCALAR * c[i];
			}
			t[TRIAD] = rt_timer_stop(t[TRIAD]);
		}

		if (run > 0) {
			for (unsigned k = 0; k < KERNELS; k++) {
				if (KERNEL_ON(k) && t[k] < best[k]) {
					best[k] = t[k];
				}
			}
		}
	}

	for (unsigned k = 0; k < KERNELS; k++) {
		if (KERNEL_ON(k)) {
			report(kernel_name[k], placement, best[k], arrays_touched[k]);
		}
	}

	// expected values
	double ea = 1.0, eb = 2.0, ec = 0.0;
	for (unsigned run = 0; run < STREAM_NTIMES; run++) {
		if (KERNEL_ON(COPY)) {
			ec = ea;
		}
		if (KERNEL_ON(SCALE)) {
			eb = SCALAR * ec;
		}
		if (KERNEL_ON(ADD)) {
			ec = ea + eb;
		}
		if (KERNEL_ON(TRIAD)) {
			ea = eb + SCALAR * ec;
		}
	}
	int errors = 0;
	for (size_t i = 0; i < n; i++) {
		if (a[i] != ea || b[i] != eb || c[i] != ec) {
			errors++;
		}
	}
	return errors;
}

int bench_main(unsigned tid)
{
	size_t lo, hi;
	rt_range(STREAM_N, tid, &lo, &hi);
	size_t n = hi - lo;
	int errors = 0;

	if (STREAM_SHARED) {
		double *a = rt_shared_alloc(STREAM_N * sizeof(double));
		double *b = rt_shared_alloc(STREAM_N * sizeof(double));
		double *c = rt_shared_alloc(STREAM_N * sizeof(double));
		errors += stream(a + lo, b + lo, c + lo, n, "shared");
	}

	if (STREAM_PRIVATE) {
		double *pa = rt_private_alloc(n * sizeof(double));
		double *pb = rt_private_alloc(n * sizeof(double));
		double *pc = rt_private_alloc(n * sizeof(double));
		errors += stream(pa, pb, pc, n, "private");
	}

	return errors != 0;
}