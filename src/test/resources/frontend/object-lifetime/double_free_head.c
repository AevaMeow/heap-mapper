#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void release_twice(Cell *head) {
    if (head == NULL) {
        return;
    }

    free(head);
    free(head);
}
