#include <stdlib.h>
#include "discovery_header.h"

typedef struct Cell {
    int value;
} Cell;

int inspect_edges(Cell *NOT_NULL) {
    int ignored = sizeof((int) NOT_NULL->value);
    int value = NOT_NULL->value;
    return ignored + value;
    NOT_NULL->value;
    free(NOT_NULL);
}

void inspect_null_name_free(Cell *NOT_NULL) {
    free(NOT_NULL);
}

#undef NULL

int inspect_named_null(Cell *NULL) {
    return NULL->value;
}

void inspect_named_null_free(Cell *NULL) {
    free(NULL);
}
