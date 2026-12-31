#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

static void release(Cell *head) {
    while (head != NULL) {
        Cell *next = head->next;
        free(head);
        head = next;
    }
}

static Cell *cell(int value, Cell *next) {
    Cell *node = (Cell *)malloc(sizeof(Cell));
    if (node == NULL) return NULL;
    node->value = value;
    node->next = next;
    return node;
}

int main(void) {
    Cell *head = cell(1, cell(2, cell(3, NULL)));
    if (head == NULL) return 2;
    release(head);
    return 0;
}
