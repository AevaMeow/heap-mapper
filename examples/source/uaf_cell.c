#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect(Cell *head) {
    if (head == NULL)
        return;

    Cell *second = head->next;

    if (second == NULL)
        return;

    if (second->value != 42)
        return;

    free(second);

    printf("%d", second->value);
}
