#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_swap(Cell *head) {
    if (head == NULL) {
        return;
    }
    if (head->next == NULL) {
        return;
    }

    Cell *first = head->next;
    Cell *second = first->next;
    head->next = second;
    first->next = head;
    (void)second->value;
}
