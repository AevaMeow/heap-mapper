#include <stdio.h>
#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect(Cell *head) {
    Cell *copy = (Cell *)malloc(sizeof(Cell));
    if (copy == NULL) return;
    copy->value = head->value + 1;
    free(copy);
    printf("%d", head->value);
}
