typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void free(void *pointer) {
    (void) pointer;
}

void inspect(Cell *head) {
    free(head);
}
