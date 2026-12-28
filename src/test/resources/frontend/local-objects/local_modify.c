#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void modify(Cell *head) {
    if (head == NULL) return;
    Cell local;
    local.value = 1;
    local.value = 42;
    local.next = head;
    Cell *current = &local;
    current->value = 43;
    (void)current->value;
}
