# Phone folders and two-way Polka sync

On Android, tap **Папка телефона → ноутбук**, select the permissions and one folder.
Read only is the default. Write access and background sharing are independent opt-ins.
Background sharing requires notification permission; the notification has a Stop button.
Android may stop the data-sync foreground service (platform time limit, force-stop, process
death); it does not silently resume on reboot. The folder grant is released on stop and
orphaned grants are released on next app start.

On Fedora, open the phone's shared folder. Select Send to create a file without replacing
an existing name, or Sync to choose a local folder. The selected pair and last successful
SHA-256 manifest are stored in the user's XDG state directory. Subsequent Sync actions
can reuse that pair. Manual sync is one-pass. Open **Pairs** and enable **Background sync**
for a saved pair to opt into a user systemd service that checks every two minutes even
after closing the Fedora window. It is off by default; an unavailable phone/share backs
off from 30 seconds up to 15 minutes. The service resolves the same explicitly shared
folder each time, and never follows a different share. A per-pair lock excludes manual
and automatic passes. Turn off individual pairs or use **Stop all background sync**
to stop and disable the user service; a file already transferring may finish safely.
Changing the local folder disables background access for that pair until opted in again.
A moved or replaced local folder (including a symlink redirect) is rejected until reselected.
Android must still allow the selected folder; its background service is independent.

- Identical bytes are skipped; changes on either side are transferred.
- Deletions are not propagated: the remaining copy restores the missing file.
- Both changed (or both initially present but different): both canonical files remain;
  the opposite version is saved as `.polka-conflict-*<hash>` alongside each original.
- A one-sided replacement first preserves the old version as `.polka-previous-*`. Those
  versions and conflict copies are not recursively synchronized.
- Symlinks, ambiguous duplicate names and directory/file collisions are not followed.
- Streams are SHA-256 checked, staged, and published only when complete; maximum per
  upload is 4 GiB. An interrupted transfer can be retried; no user file is deleted.
  SAF provider rename guarantees vary: a failing provider can leave a recoverable
  staging file or preserved old version instead of publishing a partial result.
- SHA-256 comparisons read file contents; initial comparison of large folders can be
  slow, and concurrent external modifications are not a supported transaction boundary.

The selected phone folder is scoped by its explicit SAF URI and a stable share identifier.
The reverse broker uses existing paired TLS identities and a private local Unix socket.
Only one command per phone is executed at a time.
