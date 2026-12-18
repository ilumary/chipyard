#include <stdint.h>
#include <stdio.h>

#define CHIP_ID (*(volatile uint64_t *)0x2000UL) // testchipip chip-ID register
#define SHARED  ((volatile uint64_t *)0x100000000UL) // first line of the shared window
#define ROUNDS  4

int main(void) {
    uint64_t me = CHIP_ID;  // 0 or 1

    // chip 0 writes 1, 3, 5, 7
    // chip 1 writes 2, 4, 6, 8
    for (uint64_t turn = me; turn < 2 * ROUNDS; turn += 2) {
        while (SHARED[0] != turn)
            ; // spin on the own L1 copy until the other chip takes it away
        SHARED[0] = turn + 1;  // needs write permission (T) from chip 2's L3
    }
    
    while (SHARED[0] < 2 * ROUNDS)  // chip 0 waits for chip 1's last write
        ;

    // printf goes through each chip's own tohost in its local DRAM, not over the link
    printf("chip %lu: shared = %lu\n", me, SHARED[0]);
    return SHARED[0] == 2 * ROUNDS ? 0 : 1;
}