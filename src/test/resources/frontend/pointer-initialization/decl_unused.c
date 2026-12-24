#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_unused_local(Cell *head) {
    Cell *unused;
    if (head == NULL) {
        return;
    }

    Cell *current = head->next;
    if (current == NULL) {
        return;
    }
    (void)current->value;
}
