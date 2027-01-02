// multithreaded matrix multiplication, after riscv-tests' benchmarks/mt-matmul (Christopher
// Celio): C = A * B for MATMUL_DIM x MATMUL_DIM integer matrices, with the original kernel and
// the original split of the rows of C between the threads. Changes for the NUMA platform:
//   - the matrices are in shared memory (rt_shared_alloc), so on NUMA they are in the window on
//     the memory chip, and every thread reads all of B.
//   - the size is a build parameter instead of the 16 x 16 dataset.h: the inputs are generated
//     (values 0..3, as in the original data set), and the result is checked with two checksums
//     per row instead of a stored reference;
//   - the multiplication runs MATMUL_NTIMES times between barriers. Two results: the first run,
//     in which every thread fetches the parts of A and B that the other threads initialized (on
//     NUMA, half of them on the other chip), and, as in STREAM, the fastest later run, with warm
//     caches. With the 512 KiB L2s and L2ps, both sizes stay in the caches after the first run.

#include "numa_rt.h"

#pragma GCC optimize("unroll-loops")  // from the original matmul.c

#ifndef MATMUL_DIM
#define MATMUL_DIM 96
#endif
#ifndef MATMUL_NTIMES
#define MATMUL_NTIMES 2
#endif

#if MATMUL_DIM % RT_THREADS != 0
#error "MATMUL_DIM must be a multiple of RT_THREADS"
#endif
#if (MATMUL_DIM / RT_THREADS) * MATMUL_DIM * 4 % RT_LINE != 0
#error "every thread's rows of C must be whole cache lines, so that no two threads write one line"
#endif
#if MATMUL_NTIMES < 2
#error "MATMUL_NTIMES must be at least 2: the first run is not counted"
#endif

#define STR_(x) #x
#define STR(x) STR_(x)

typedef int data_t;

// riscv-tests matmul.c: https://github.com/riscv-software-src/riscv-tests/blob/master/benchmarks/mt-matmul/matmul.c
// adjusted with this thread's rows [lo, hi) of C instead of coreid and ncores
static void matmul(size_t lo, size_t hi, size_t lda, const data_t A[], const data_t B[], data_t C[]) {
	for (size_t i = 0; i < lda; i++) {
		for (size_t j = lo; j < hi; j++) {
			data_t sum = 0;
			for (size_t k = 0; k < lda; k++) {
				sum += A[j * lda + k] * B[k * lda + i];
			}
			C[i + j * lda] = sum;
		}
	}
}

// Element (row, col) of input matrix m (0 = A, 1 = B): a hash of its position, 0..3.
static data_t input(unsigned m, size_t row, size_t col) {
	uint32_t x = (uint32_t)((m * MATMUL_DIM + row) * MATMUL_DIM + col);
	return (data_t)((x * 2654435761u) >> 30);
}

// Checks rows [lo, hi) of C: for every row j, sum_i C[j][i] = sum_k A[j][k] * sum_i B[k][i],
// and the same with column weights i + 1. Returns the number of wrong rows.
static int check(size_t lo, size_t hi, const data_t A[], const data_t B[], const data_t C[]) {
	const size_t n = MATMUL_DIM;
	int64_t sum_b[MATMUL_DIM], weighted_b[MATMUL_DIM];
	for (size_t k = 0; k < n; k++) {
		sum_b[k] = 0;
		weighted_b[k] = 0;
		for (size_t i = 0; i < n; i++) {
			sum_b[k] += B[k * n + i];
			weighted_b[k] += (int64_t)(i + 1) * B[k * n + i];
		}
	}
	int errors = 0;
	for (size_t j = lo; j < hi; j++) {
		int64_t got = 0, got_weighted = 0, want = 0, want_weighted = 0;
		for (size_t i = 0; i < n; i++) {
			got += C[j * n + i];
			got_weighted += (int64_t)(i + 1) * C[j * n + i];
		}
		for (size_t k = 0; k < n; k++) {
			want += A[j * n + k] * sum_b[k];
			want_weighted += A[j * n + k] * weighted_b[k];
		}
		if (got != want || got_weighted != want_weighted) {
			errors++;
		}
	}
	return errors;
}

int bench_main(unsigned tid) {
	const size_t n = MATMUL_DIM;
	data_t *A = rt_shared_alloc(n * n * sizeof(data_t));
	data_t *B = rt_shared_alloc(n * n * sizeof(data_t));
	data_t *C = rt_shared_alloc(n * n * sizeof(data_t));
	size_t lo, hi;
	rt_range(n, tid, &lo, &hi);

	for (size_t j = lo; j < hi; j++) {
		for (size_t k = 0; k < n; k++) {
			A[j * n + k] = input(0, j, k);
			B[j * n + k] = input(1, j, k);
			C[j * n + k] = 0;
		}
	}

	uint64_t first = 0, best = UINT64_MAX;
	for (unsigned run = 0; run < MATMUL_NTIMES; run++) {
		uint64_t t = rt_timer_start();
		matmul(lo, hi, n, A, B, C);
		t = rt_timer_stop(t);
		if (run == 0) {
			first = t;
		} else if (t < best) {
			best = t;
		}
	}

	rt_report("matmul_" STR(MATMUL_DIM) "_cold", first, (uint64_t)n * n * n);
	rt_report("matmul_" STR(MATMUL_DIM), best, (uint64_t)n * n * n);

	return check(lo, hi, A, B, C) != 0;
}