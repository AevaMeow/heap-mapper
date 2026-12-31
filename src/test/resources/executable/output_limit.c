#include <stdio.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect(Cell *head) {
    int index;
    printf("%d", head->value);
    for (index = 0; index < 250000; index++) {
        fputs("0123456789012345678901234567890123456789\n", stderr);
    }
}
