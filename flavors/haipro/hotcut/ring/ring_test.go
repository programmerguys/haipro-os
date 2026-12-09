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
