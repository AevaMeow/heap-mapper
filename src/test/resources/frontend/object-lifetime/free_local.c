#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void free_local(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell local;
    Cell *current = &local;
    free(current);
}
