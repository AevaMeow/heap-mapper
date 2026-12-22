#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_local_zero(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *current = 0;
    current = head->next;
    if (current == 0) {
        return;
    }

    (void)current->value;
}
