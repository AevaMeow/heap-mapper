#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void release(Cell *head) {
    if (head == NULL) return;
    free(head);
}
