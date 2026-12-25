package notify

import (
	"os"
	"path/filepath"
	"runtime"
	"strings"
)

const emulatedParent = "/storage/emulated"

// MediaProvider can return ENOENT for getattr on the mount itself while
// allowing traversal into a numbered user directory. Never skip the user
// directory, the watch root, or any other failed lookup.
func hiddenEmulatedParent(path string, err error) bool {
	pe, ok := err.(*os.PathError)
	if !ok || pe.Op != "lstat" || pe.Path != emulatedParent || !os.IsNotExist(pe) ||
		!strings.HasPrefix(path, emulatedParent+"/") {
		return false
	}
	user := strings.SplitN(path[len(emulatedParent)+1:], "/", 2)[0]
	return user != "" && strings.Trim(user, "0123456789") == ""
}

func skipAndroidParent(path string, err error) bool {
	return runtime.GOOS == "android" && hiddenEmulatedParent(path, err)
}

// EvalWatchSymlinks preserves the usual resolver unless FUSE hid exactly
// /storage/emulated. The notify walk still checks every remaining component.
func EvalWatchSymlinks(path string) (string, error) {
	root, err := filepath.EvalSymlinks(path)
	if skipAndroidParent(path, err) {
		return canonical(path)
	}
	return root, err
}
