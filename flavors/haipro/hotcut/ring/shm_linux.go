//go:build linux || android

package ring

import (
	"os"
	"syscall"
	"unsafe"
)

const mfdCloexec = 0x1

// sharedFile creates an anonymous memfd (no path, no tmpfs quota surprises).
// This is an IPC buffer, not a code file: the red line against memfd applies
// to loading .hbc bundles, which stay fs-verity sealed files on disk.
func sharedFile(name string, size int64) (*os.File, error) {
	label, err := syscall.BytePtrFromString("hotcut-" + name)
	if err != nil {
		return nil, err
	}
	fd, _, errno := syscall.Syscall(syscall.SYS_MEMFD_CREATE, uintptr(unsafe.Pointer(label)), mfdCloexec, 0)
	if errno != 0 {
		// Old kernels or a restrictive policy: fall back to an unlinked file.
		return tempShared(name, size)
	}
	f := os.NewFile(fd, "memfd:hotcut-"+name)
	if err := f.Truncate(size); err != nil {
		_ = f.Close()
		return nil, err
	}
	return f, nil
}

// AdviseWillNeed pre-faults a mapping (zero privilege; no mlock).
func AdviseWillNeed(mem []byte) { _ = syscall.Madvise(mem, syscall.MADV_WILLNEED) }
