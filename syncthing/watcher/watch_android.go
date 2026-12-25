package fs

import "github.com/syncthing/notify"

// watchPaths resolves the root before notify resolves the watch path again.
// Both passes must be able to traverse Android's hidden FUSE parent.
func init() {
	evalSymlinks = notify.EvalWatchSymlinks
}
