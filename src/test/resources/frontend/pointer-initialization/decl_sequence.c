#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_sequence(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *current = NULL;
    current = head->next;
    if (current == NULL) {
        return;
    }
    current = head;
    (void)current->value;
}
