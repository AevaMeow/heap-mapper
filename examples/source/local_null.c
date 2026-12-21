#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_local_null(Cell *head) {
    Cell *current = NULL;
    if (current != NULL) {
        (void)current->value;
    }
    (void)head;
}
