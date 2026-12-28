#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void fill(Cell *head) {
    if (head == NULL) return;
    Cell *fresh = malloc(sizeof(Cell));
    fresh->value = 1;
    fresh->next = head;
    (void)fresh->next;
}
