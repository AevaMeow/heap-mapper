#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

static Cell *pick(Cell *head) {
    return head->next;
}

void inspect_assigned_by_call(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *current;
    current = pick(head);
    (void)current->value;
}
