#include <cstdio>
#include <string>

struct Cell {
    int value;
    Cell *next;
};

void inspect(Cell *head) {
    std::string label = "value";
    std::printf("%d", head->value);
}
