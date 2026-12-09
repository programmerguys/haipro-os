// Package ring is the lock-free single-producer / single-consumer frame ring
// that broker-mux and its workers share through one mmap'd file descriptor
// (memfd on Linux and Android, an unlinked temporary file elsewhere), handed
// over with SCM_RIGHTS.
//
// The layout is fixed and language neutral, so a worker written in Java
// (MappedByteBuffer + VarHandle acquire/release) or C (stdatomic) can map the
// same descriptor:
//
//	offset  size  field
//	0       4     magic   "HPRG" (0x48505247, little endian)
//	4       4     version (1)
//	8       8     capacity of the data region in bytes (power of two)
//	64      8     head: bytes ever written by the producer (monotonic)
//	128     8     tail: bytes ever consumed by the consumer (monotonic)
//	192     4     parked: 1 while the consumer is about to block on its wake-up socket
//	256     cap   data region
//
// head, tail and parked sit on separate cache lines. A record is a 4-byte
// payload length, a 4-byte kind (0 data, 1 padding up to the end of the
// region) and the payload, padded to 8 bytes; a record never wraps. All
// cursor reads are acquire loads and cursor writes release stores (Go's
// sync/atomic is sequentially consistent, which is stronger).
//
// Wake-ups use one byte on a Unix socket, never a lock: the consumer sets
// parked, re-checks the ring and only then blocks; the producer, after
// publishing, clears parked with a compare-and-swap and writes one byte only
// if it won. There is no lost wake-up and no syscall per frame while the
// consumer keeps up. No io_uring and no mlock are involved: the mapping is
// pre-faulted with madvise(MADV_WILLNEED), which needs no privilege.
package ring

import (
	"encoding/binary"
	"errors"
	"fmt"
	"os"
	"sync/atomic"
	"unsafe"
)

const (
	Magic      = 0x48505247
	Version    = 1
	HeaderSize = 256

	offMagic   = 0
	offVersion = 4
	offCap     = 8
	offHead    = 64
	offTail    = 128
	offParked  = 192

	recHeader = 8
	kindData  = 0
	kindPad   = 1

	// MinCapacity and MaxCapacity bound the data region.
	MinCapacity = 4 << 10
	MaxCapacity = 256 << 20
)

var (
	// ErrFull means the frame does not fit right now; the consumer is behind.
	ErrFull = errors.New("ring: full")
	// ErrTooLarge means the frame can never fit.
	ErrTooLarge = errors.New("ring: frame too large")
	// ErrCorrupt means the shared header or a record is not what this version writes.
	ErrCorrupt = errors.New("ring: corrupt")
)

// Ring is one direction of a worker channel. One goroutine (or one process)
// may push and one may pop; callers serialize their own side.
type Ring struct {
	mem  []byte
	data []byte
	cap  uint64
	mask uint64
	head *uint64
	tail *uint64
	park *uint32
	file *os.File
}

// Create allocates a shared ring with a data region of capacity bytes (a
// power of two) and returns it with the descriptor to hand to the peer.
func Create(name string, capacity int) (*Ring, error) {
	if capacity < MinCapacity || capacity > MaxCapacity || capacity&(capacity-1) != 0 {
		return nil, fmt.Errorf("ring: capacity %d is not a power of two in [%d, %d]", capacity, MinCapacity, MaxCapacity)
	}
	f, err := sharedFile(name, int64(HeaderSize+capacity))
	if err != nil {
		return nil, err
	}
	mem, err := mapFile(f, HeaderSize+capacity)
	if err != nil {
		_ = f.Close()
		return nil, err
	}
	binary.LittleEndian.PutUint32(mem[offMagic:], Magic)
	binary.LittleEndian.PutUint32(mem[offVersion:], Version)
	binary.LittleEndian.PutUint64(mem[offCap:], uint64(capacity))
	return wrap(mem, f)
}

// Open maps a ring the peer created. The file is kept open until Close.
func Open(f *os.File) (*Ring, error) {
	info, err := f.Stat()
	if err != nil {
		return nil, err
	}
	size := info.Size()
	if size < HeaderSize+MinCapacity || size > HeaderSize+MaxCapacity {
		return nil, ErrCorrupt
	}
	mem, err := mapFile(f, int(size))
	if err != nil {
		return nil, err
	}
	// The capacity comes from a peer: compare it without adding to it (no
	// uint64 wrap-around) and insist on the power of two the mask relies on.
	capacity := binary.LittleEndian.Uint64(mem[offCap:])
	if binary.LittleEndian.Uint32(mem[offMagic:]) != Magic || binary.LittleEndian.Uint32(mem[offVersion:]) != Version ||
		capacity != uint64(size)-HeaderSize || capacity&(capacity-1) != 0 {
		_ = unmap(mem)
		return nil, ErrCorrupt
	}
	return wrap(mem, f)
}

func wrap(mem []byte, f *os.File) (*Ring, error) {
	capacity := binary.LittleEndian.Uint64(mem[offCap:])
	AdviseWillNeed(mem)
	return &Ring{mem: mem, data: mem[HeaderSize:], cap: capacity, mask: capacity - 1,
		head: (*uint64)(unsafe.Pointer(&mem[offHead])), tail: (*uint64)(unsafe.Pointer(&mem[offTail])),
		park: (*uint32)(unsafe.Pointer(&mem[offParked])), file: f}, nil
}

// File is the descriptor backing the ring (for SCM_RIGHTS).
func (r *Ring) File() *os.File { return r.file }

// Capacity is the size of the data region.
func (r *Ring) Capacity() int { return int(r.cap) }

// MaxFrame is the largest payload Push accepts.
func (r *Ring) MaxFrame() int { return int(r.cap/2) - recHeader }

// Close unmaps the ring and closes its descriptor. It is idempotent; the
// owner must make sure no Push or Pop runs during or after it.
func (r *Ring) Close() error {
	var err error
	if r.mem != nil {
		err = unmap(r.mem)
		r.mem, r.data = nil, nil
	}
	if r.file != nil {
		if cerr := r.file.Close(); err == nil {
			err = cerr
		}
		r.file = nil
	}
	return err
}

func align8(n uint64) uint64 { return (n + 7) &^ 7 }

// Push publishes one frame. It never blocks: ErrFull asks the caller to
// retry once the consumer has made room. It reports whether the consumer was
// parked, in which case the caller must send one wake-up byte.
func (r *Ring) Push(payload []byte) (wake bool, err error) {
	if len(payload) > r.MaxFrame() {
		return false, ErrTooLarge
	}
	need := align8(recHeader + uint64(len(payload)))
	head := atomic.LoadUint64(r.head)
	tail := atomic.LoadUint64(r.tail)
	// tail is written by the peer: a value ahead of head (or a head that is
	// not record aligned) would make the free-space arithmetic wrap around and
	// let this push overwrite unread records.
	if head-tail > r.cap || head&7 != 0 {
		return false, ErrCorrupt
	}
	pos := head & r.mask
	pad := uint64(0)
	if pos+need > r.cap {
		pad = r.cap - pos
	}
	if r.cap-(head-tail) < pad+need {
		return false, ErrFull
	}
	if pad > 0 {
		binary.LittleEndian.PutUint32(r.data[pos:], uint32(pad-recHeader))
		binary.LittleEndian.PutUint32(r.data[pos+4:], kindPad)
		head += pad
		pos = 0
	}
	binary.LittleEndian.PutUint32(r.data[pos:], uint32(len(payload)))
	binary.LittleEndian.PutUint32(r.data[pos+4:], kindData)
	copy(r.data[pos+recHeader:], payload)
	atomic.StoreUint64(r.head, head+need) // release: the record is visible before the cursor
	return atomic.CompareAndSwapUint32(r.park, 1, 0), nil
}

// Pop copies out the next frame, or returns nil when the ring is empty.
func (r *Ring) Pop() ([]byte, error) {
	for {
		tail := atomic.LoadUint64(r.tail)
		head := atomic.LoadUint64(r.head) // acquire: records up to head are complete
		if tail == head {
			return nil, nil
		}
		if head-tail > r.cap || tail&7 != 0 {
			return nil, ErrCorrupt
		}
		pos := tail & r.mask
		n := uint64(binary.LittleEndian.Uint32(r.data[pos:]))
		kind := binary.LittleEndian.Uint32(r.data[pos+4:])
		size := align8(recHeader + n)
		if pos+size > r.cap || tail+size > head {
			return nil, ErrCorrupt
		}
		switch kind {
		case kindPad:
			atomic.StoreUint64(r.tail, tail+size)
			continue
		case kindData:
			out := make([]byte, n)
			copy(out, r.data[pos+recHeader:pos+recHeader+n])
			atomic.StoreUint64(r.tail, tail+size) // release: the slot may be reused only after the copy
			return out, nil
		default:
			return nil, ErrCorrupt
		}
	}
}

// Park marks the consumer as about to block. The consumer must Pop once more
// after Park and block only if that Pop is still empty.
func (r *Ring) Park() { atomic.StoreUint32(r.park, 1) }

// Unpark clears the parked flag (the consumer found work after all).
func (r *Ring) Unpark() { atomic.StoreUint32(r.park, 0) }

// Len is the number of bytes waiting (records, headers and padding).
func (r *Ring) Len() int { return int(atomic.LoadUint64(r.head) - atomic.LoadUint64(r.tail)) }
