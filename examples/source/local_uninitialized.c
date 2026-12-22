#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_local_uninitialized(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *current;
    current = head->next;
    (void)current->value;
}
