typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

extern void free(void *pointer);

void inspect(Cell *head) {
    free(head);
}
