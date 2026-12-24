#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_two_on_line(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *first = head, *second = first->next;
    if (second == NULL) {
        return;
    }
    (void)second->value;
}
