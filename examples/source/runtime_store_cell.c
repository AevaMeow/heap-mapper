#include <stddef.h>
#include <stdio.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_store(Cell *head) {
    if (head == NULL)
        return;

    head->next = head;

    printf("%d", head->value);
}
