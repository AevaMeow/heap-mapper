#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void release_through_alias(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *alias = head;
    free(head);
    (void)alias->value;
}
