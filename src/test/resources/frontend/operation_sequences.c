#include <stdio.h>
#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_sequences(Cell *source, Cell *other, int release, int read) {
    printf("%d", source->value);
    Cell *alias = source;
    free(alias);
    printf("%d", source->value);
    free(source);

    source = other;
    printf("%d", source->value);

    if (release)
        free(other);
    if (read)
        printf("%d", other->value);

    free(other->next);
    printf("%d", (other + 1)->value);

    return;
    free(other);
    printf("%d", other->value);
}
