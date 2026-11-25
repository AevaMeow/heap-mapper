#include <stdlib.h>

typedef struct Packet {
    int value;
    struct Packet *next;
} Packet;

void inspect_packet(Packet *root) {
    free(root);
}
