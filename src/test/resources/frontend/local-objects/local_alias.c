#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void alias(Cell *head) {
    if (head == NULL) return;
    Cell local;
    local.value = 7;
    local.next = head;
    Cell *first = &local;
    Cell *second = &local;
    first->value = 8;
    second->value = 9;
    (void)second->value;
}
