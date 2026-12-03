#include <cstdlib>
static void touch(int) {}
static int destructions;

static void verify_cleanup() {
    if (destructions != 2) {
        std::abort();
    }
}

struct Cell {
    int value;
    Cell *next;

    ~Cell() {
        ++destructions;
    }
};

struct CleanupVerifier {
    CleanupVerifier() {
        std::atexit(verify_cleanup);
    }
} cleanup_verifier;

void inspect(Cell *head) {
    touch(head->value);
}
