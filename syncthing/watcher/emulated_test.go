package notify

import (
	"os"
	"testing"
)

func TestHiddenEmulatedParent(t *testing.T) {
	const root = "/storage/emulated/0/Pictures"
	missing := &os.PathError{Op: "lstat", Path: emulatedParent, Err: os.ErrNotExist}
	for _, tc := range []struct {
		path string
		err  error
		want bool
	}{
		{root, missing, true},
		{"/storage/emulated/10", missing, true},
		{"/storage/emulated/999/相册/", missing, true},
		{emulatedParent, missing, false},
		{"/storage/emulated/", missing, false},
		{"/storage/emulated/../0", missing, false},
		{"/storage/emulated/0other/Pictures", missing, false},
		{"/storage/emulated-other/0", missing, false},
		{root, nil, false},
		{root, os.ErrNotExist, false},
		{root, &os.PathError{Op: "lstat", Path: emulatedParent, Err: os.ErrPermission}, false},
		{root, &os.PathError{Op: "readlink", Path: emulatedParent, Err: os.ErrNotExist}, false},
		{root, &os.PathError{Op: "lstat", Path: "/storage/emulated/0", Err: os.ErrNotExist}, false},
		{root, &os.PathError{Op: "lstat", Path: root, Err: os.ErrNotExist}, false},
	} {
		if got := hiddenEmulatedParent(tc.path, tc.err); got != tc.want {
			t.Errorf("hiddenEmulatedParent(%q, %v) = %v, want %v", tc.path, tc.err, got, tc.want)
		}
	}
}
