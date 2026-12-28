#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void pair(Cell *head) {
    if (head == NULL) return;
    Cell first;
    Cell second;
    first.value = 1;
    second.value = 2;
    first.next = head;
    second.next = head;
    Cell *a = &first;
    Cell *b = &second;
    a->value = b->value;
    (void)a->next;
}
