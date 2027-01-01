## Fixed

- Live search includes visible mounted disks and nested Btrfs subvolumes within the existing shared root. No changes to folder contents or sharing permissions.
- Search matches folder/collection names as well as filenames, prioritizing direct names ahead of inherited path matches. Scoped searches stay inside the selected directory.
- Search retains bounded live traversal and the existing file index; results are not an exhaustive inventory.

## Verification

- A temporary marker on an actual nested SSD subvolume was missed by the old traversal and found with the new mount-aware traversal. Collection-name and direct-name search regression passed; global and SSD-scoped paths returned all images in a known local collection. Physical Android search has not been verified.
- Android product code unchanged; version advanced for the unified release.
