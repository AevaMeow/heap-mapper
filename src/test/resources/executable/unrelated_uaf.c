#include <stdio.h>
#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect(Cell *head) {
    int *other = (int *)malloc(sizeof(int));
    free(other);
    *other = 1;
    printf("%d", head->value);
}
