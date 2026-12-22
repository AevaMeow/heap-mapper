#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_store_sequence(Cell *head) {
    if (head == NULL) {
        return;
    }

    head->next = NULL;
    head->next = head;
    Cell *second = head->next;
    (void)second->value;
}
