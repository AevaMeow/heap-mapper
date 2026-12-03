#include <cstdlib>
static void touch(int) {}
struct Cell {
    int value;
    Cell *next;
};

void inspect(Cell *head) {
    if (head == nullptr || head->value != 7) {
        std::abort();
    }
    if (head->next != nullptr) {
        if (head->next->value != 19) {
            std::abort();
        }
        if (head->next->next != nullptr && head->next->next != head) {
            std::abort();
        }
    }
    touch(head->value);
}
