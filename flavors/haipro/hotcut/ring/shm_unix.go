//go:build unix

package ring

import (
	"os"
	"syscall"
)

func mapFile(f *os.File, size int) ([]byte, error) {
	return syscall.Mmap(int(f.Fd()), 0, size, syscall.PROT_READ|syscall.PROT_WRITE, syscall.MAP_SHARED)
}

func unmap(mem []byte) error { return syscall.Munmap(mem) }

// tempShared is the portable fallback: a temporary file unlinked at once, so
// only the descriptor (and the processes it is passed to) can reach it.
func tempShared(name string, size int64) (*os.File, error) {
	f, err := os.CreateTemp("", "hotcut-"+name+"-*")
	if err != nil {
		return nil, err
	}
	_ = os.Remove(f.Name())
	if err := f.Truncate(size); err != nil {
		_ = f.Close()
		return nil, err
	}
	return f, nil
}
