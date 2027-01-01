#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void release_then_read(Cell *head) {
    if (head == NULL) {
        return;
    }

    free(head);
    (void)head->value;
}
