#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void release_guarded_null(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *second = head->next;

    if (second == NULL) {
        free(second);
    }
}
