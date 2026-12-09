package ring

import (
	"bytes"
	"encoding/binary"
	"errors"
	"math/rand/v2"
	"os"
	"sync"
	"syscall"
	"testing"
)

func TestPushPopOrderAndWrap(t *testing.T) {
	r, err := Create("t", MinCapacity)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	if r.MaxFrame() != MinCapacity/2-recHeader {
		t.Fatalf("max frame %d", r.MaxFrame())
	}
	// Many rounds of odd sizes force padding records at the end of the region.
	for i := 0; i < 5000; i++ {
		msg := bytes.Repeat([]byte{byte(i)}, 1+i%700)
		if _, err := r.Push(msg); err != nil {
			t.Fatalf("push %d: %v", i, err)
		}
		got, err := r.Pop()
		if err != nil || !bytes.Equal(got, msg) {
			t.Fatalf("pop %d: %v %d bytes", i, err, len(got))
		}
	}
	if got, _ := r.Pop(); got != nil {
		t.Fatal("ring should be empty")
	}
}

func TestFullAndTooLarge(t *testing.T) {
	r, err := Create("t", MinCapacity)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	if _, err := r.Push(make([]byte, r.MaxFrame()+1)); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("want ErrTooLarge, got %v", err)
	}
	n := 0
	for {
		_, err := r.Push(make([]byte, 100))
		if errors.Is(err, ErrFull) {
			break
		}
		if err != nil {
			t.Fatal(err)
		}
		n++
	}
	if n != MinCapacity/112 {
		t.Fatalf("fit %d frames of 100 bytes", n)
	}
	if _, err := r.Pop(); err != nil {
		t.Fatal(err)
	}
	if _, err := r.Push(make([]byte, 100)); err != nil {
		t.Fatalf("room after pop: %v", err)
	}
}

func TestCapacityAndHeaderValidation(t *testing.T) {
	for _, c := range []int{1000, MinCapacity / 2, MinCapacity + 8} {
		if _, err := Create("t", c); err == nil {
			t.Fatalf("capacity %d accepted", c)
		}
	}
	r, err := Create("t", MinCapacity)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	binary.LittleEndian.PutUint32(r.mem[offMagic:], 0xdeadbeef)
	if _, err := Open(dup(t, r.File())); !errors.Is(err, ErrCorrupt) {
		t.Fatalf("bad magic accepted: %v", err)
	}
	binary.LittleEndian.PutUint32(r.mem[offMagic:], Magic)
	// A corrupt record length is detected, not followed out of bounds.
	if _, err := r.Push([]byte("hello")); err != nil {
		t.Fatal(err)
	}
	binary.LittleEndian.PutUint32(r.data[0:], 1<<30)
	if _, err := r.Pop(); !errors.Is(err, ErrCorrupt) {
		t.Fatalf("corrupt length accepted: %v", err)
	}
}

func dup(t *testing.T, f *os.File) *os.File {
	t.Helper()
	fd, err := syscall.Dup(int(f.Fd()))
	if err != nil {
		t.Fatal(err)
	}
	return os.NewFile(uintptr(fd), "dup")
}

// Two mappings of the same descriptor see each other's frames: the property
// SCM_RIGHTS hand-over relies on.
func TestSharedMappingSPSCStress(t *testing.T) {
	prod, err := Create("stress", 64<<10)
	if err != nil {
		t.Fatal(err)
	}
	defer prod.Close()
	cons, err := Open(dup(t, prod.File()))
	if err != nil {
		t.Fatal(err)
	}
	defer cons.Close()
	const total = 200000
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		rng := rand.New(rand.NewPCG(1, 2))
		buf := make([]byte, 2048)
		for i := 0; i < total; {
			n := 8 + rng.IntN(1500)
			binary.LittleEndian.PutUint64(buf, uint64(i))
			for j := 8; j < n; j++ {
				buf[j] = byte(i + j)
			}
			if _, err := prod.Push(buf[:n]); errors.Is(err, ErrFull) {
				continue
			} else if err != nil {
				t.Error(err)
				return
			}
			i++
		}
	}()
	for i := 0; i < total; {
		b, err := cons.Pop()
		if err != nil {
			t.Fatal(err)
		}
		if b == nil {
			continue
		}
		if got := binary.LittleEndian.Uint64(b); got != uint64(i) {
			t.Fatalf("frame %d out of order (got %d)", i, got)
		}
		for j := 8; j < len(b); j++ {
			if b[j] != byte(i+j) {
				t.Fatalf("frame %d torn at byte %d", i, j)
			}
		}
		i++
	}
	wg.Wait()
}

func TestParkWakeProtocol(t *testing.T) {
	r, err := Create("park", MinCapacity)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	if wake, _ := r.Push([]byte("a")); wake {
		t.Fatal("no wake-up without a parked consumer")
	}
	_, _ = r.Pop()
	r.Park()
	if wake, _ := r.Push([]byte("b")); !wake {
		t.Fatal("a parked consumer must be woken")
	}
	if wake, _ := r.Push([]byte("c")); wake {
		t.Fatal("only one wake-up per park")
	}
}

// Red team P1-1: the capacity in the shared header comes from the peer. One
// that is not exactly the mapped data region, or not a power of two (the mask
// would then alias records), is refused instead of trusted.
func TestOpenRefusesForgedCapacity(t *testing.T) {
	r, err := Create("forged", 8192)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	for _, forged := range []uint64{
		6144,                  // smaller than the region and not a power of two
		^uint64(0) - 255,      // capacity + HeaderSize wraps around to 0 in uint64
		^uint64(0) - 255 + 64, // wraps around to a small positive size
		4096,                  // a power of two, but not the region that is mapped
	} {
		binary.LittleEndian.PutUint64(r.mem[offCap:], forged)
		if _, err := Open(dup(t, r.File())); !errors.Is(err, ErrCorrupt) {
			t.Fatalf("forged capacity %d accepted: %v", forged, err)
		}
	}
	binary.LittleEndian.PutUint64(r.mem[offCap:], 8192)
	peer, err := Open(dup(t, r.File()))
	if err != nil {
		t.Fatalf("the honest header must still open: %v", err)
	}
	_ = peer.Close()
}

// Red team P1-1: a peer that moves tail past head would make the free-space
// computation wrap around; Push must report corruption, not overwrite records.
func TestPushRefusesCorruptCursors(t *testing.T) {
	r, err := Create("cursors", 4096)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	if _, err := r.Push([]byte("one")); err != nil {
		t.Fatal(err)
	}
	head := *r.head
	*r.tail = head + 64 // tail ahead of head: head-tail wraps to ~2^64
	if _, err := r.Push([]byte("two")); !errors.Is(err, ErrCorrupt) {
		t.Fatalf("tail ahead of head accepted: %v", err)
	}
	*r.tail = 0
	*r.head = head + 3 // not record aligned
	if _, err := r.Push([]byte("two")); !errors.Is(err, ErrCorrupt) {
		t.Fatalf("misaligned head accepted: %v", err)
	}
	*r.head = head
	if _, err := r.Push([]byte("two")); err != nil {
		t.Fatalf("sane cursors must push: %v", err)
	}
}

// Red team P1-2: Close is idempotent (both owners of a failed start may call it).
func TestCloseIsIdempotent(t *testing.T) {
	r, err := Create("twice", 4096)
	if err != nil {
		t.Fatal(err)
	}
	if err := r.Close(); err != nil {
		t.Fatal(err)
	}
	if err := r.Close(); err != nil {
		t.Fatalf("second Close: %v", err)
	}
}

// The case the old size check missed: a region whose size matches the header
// exactly but is not a power of two (r.mask would alias distinct offsets).
func TestOpenRefusesNonPowerOfTwoRegion(t *testing.T) {
	const capacity = 6144
	f, err := os.CreateTemp(t.TempDir(), "ring")
	if err != nil {
		t.Fatal(err)
	}
	hdr := make([]byte, HeaderSize+capacity)
	binary.LittleEndian.PutUint32(hdr[offMagic:], Magic)
	binary.LittleEndian.PutUint32(hdr[offVersion:], Version)
	binary.LittleEndian.PutUint64(hdr[offCap:], capacity)
	if _, err := f.Write(hdr); err != nil {
		t.Fatal(err)
	}
	r, err := Open(f)
	if !errors.Is(err, ErrCorrupt) {
		if r != nil {
			_ = r.Close()
		}
		t.Fatalf("non power-of-two capacity accepted: %v", err)
	}
	_ = f.Close()
}
