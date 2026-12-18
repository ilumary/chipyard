#include <stdint.h>
#include <riscv-pk/encoding.h>

#define ROUNDS 4

// 64 byte cache line
volatile uint64_t shared[8] __attribute__((aligned(64)));

static void play(uint64_t me) {
	for (uint64_t turn = me; turn < 2 * ROUNDS; turn += 2) {
    	while (shared[0] != turn) {}
    	shared[0] = turn + 1;
  	}
}

void __main(void) {
	if (read_csr(mhartid) == 1) { play(1); }
  	for (;;) { __asm__ volatile ("wfi"); }
}

int main(void) {
	play(0);
	while (shared[0] != 2 * ROUNDS) {}
	return 0; // exit(0) writes tohost = 1 
}
