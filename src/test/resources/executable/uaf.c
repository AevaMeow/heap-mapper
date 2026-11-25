#include <stdio.h>
#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect(Cell *head) {
    free(head);
    printf("%d", head->value);
}
