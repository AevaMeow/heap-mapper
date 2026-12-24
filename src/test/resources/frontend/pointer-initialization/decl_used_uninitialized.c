#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_used_uninitialized(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *current;
    (void)current->value;
    (void)head->next;
}
