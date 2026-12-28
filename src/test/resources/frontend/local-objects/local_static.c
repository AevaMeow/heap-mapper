#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void cached(Cell *head) {
    if (head == NULL) return;
    static Cell cache;
    cache.next = head;
    Cell *current = &cache;
    (void)current->value;
}
