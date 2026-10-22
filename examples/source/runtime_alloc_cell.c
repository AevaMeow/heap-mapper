#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_alloc(Cell *head) {
    if (head == NULL)
        return;

    Cell *second = malloc(sizeof(Cell));
    printf("%d", head->value);
}
