//go:build unix && !linux && !android

package ring

import (
	"os"
	"syscall"
	"unsafe"
)

func sharedFile(name string, size int64) (*os.File, error) { return tempShared(name, size) }

const madvWillNeed = 3 // MADV_WILLNEED on Darwin and the BSDs

// AdviseWillNeed pre-faults a mapping (zero privilege; no mlock).
func AdviseWillNeed(mem []byte) {
	if len(mem) == 0 {
		return
	}
	_, _, _ = syscall.Syscall(syscall.SYS_MADVISE, uintptr(unsafe.Pointer(&mem[0])), uintptr(len(mem)), madvWillNeed)
}
