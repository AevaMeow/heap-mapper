#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect(Cell *head) {
    Cell *second = head->next;
    free(second);
    (void)second->value;
}
