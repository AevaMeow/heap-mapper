#include <cstdio>
#include <string>

struct Cell {
    int value;
    Cell *next;
};

void inspect(Cell *head) {
    (void)head;
    std::printf("%d", head->value);
}
