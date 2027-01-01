#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void release_alias_twice(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *alias = head;
    free(head);
    free(alias);
}
