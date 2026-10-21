#include <stddef.h>

typedef struct Artifact {
    int payload;
    struct Artifact *following;
} Artifact;

int inspect_artifact(Artifact *root) {
    if (root != NULL) {
        return root->payload;
    }
    return 0;
}
