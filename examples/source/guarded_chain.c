#include <stddef.h>
#include <stdio.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_chain(Cell *head) {
    if (head == NULL)
        return;

    Cell *second = head->next;
    if (second == NULL)
        return;

    if (second->value != 42)
        return;

    printf("%d", second->value);
}
