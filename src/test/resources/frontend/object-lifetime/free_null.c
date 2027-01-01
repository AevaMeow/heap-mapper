#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void release_null(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *second = NULL;
    free(second);
    (void)head;
}
