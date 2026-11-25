typedef struct Cell {
    int value;
} Cell;

void free(void *pointer) {
    (void) pointer;
}

void inspect_user_free(Cell *head) {
    free(head);
}
