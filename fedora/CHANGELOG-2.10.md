## Fixed

- Live search includes visible mounted disks and nested Btrfs subvolumes within the existing shared root. No changes to folder contents or sharing permissions.
- Search retains bounded live traversal and the existing file index; results are not an exhaustive inventory.

## Verification

- A temporary marker on an actual nested SSD subvolume was missed by the old traversal and found with the new mount-aware traversal. Existing search-word regression passed. Physical Android search has not been verified.
- Android product code unchanged; version advanced for the unified release.
