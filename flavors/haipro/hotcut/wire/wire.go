// Package wire defines what broker-mux and a worker exchange: the binary
// frame header carried in the shared rings, the duplex channel (two rings plus
// 1-byte wake-ups), and the control socket (JSON lines, with the two ring
// descriptors passed once through SCM_RIGHTS; after the welcome the same
// connection carries the wake-ups).
package wire

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"runtime"
	"sync"
	"syscall"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/ring"
)

// Proto is bumped on any incompatible change to frames or control messages.
// 2: the welcome carries only the two rings; the control connection itself is
// the wake channel after it (no socket is passed in flight any more).
const Proto = 2

// Frame types. Data frames carry client traffic; the rest are in-band
// barriers, so their order relative to data is exactly the ring order.
const (
	// mux -> worker
	TOpen     byte = 1  // a client connection opened (payload: JSON ConnMeta)
	TData     byte = 2  // one client message
	TClose    byte = 3  // the client connection closed
	TActivate byte = 10 // you hold the active token now (payload: token)
	TQuiesce  byte = 11 // finish everything in flight, close writes, answer TQuiesced
	TProbe    byte = 12 // health probe after activation (payload: token)

	// worker -> mux
	TSend     byte = 20 // a message to a client connection (FlagEnd closes it after)
	TAck      byte = 21 // every frame with id <= Frame.ID is done
	TActive   byte = 30 // token accepted, writes open
	TQuiesced byte = 31 // drained, writes closed, back to warm standby
	TProbeOK  byte = 32 // probe answered through the data path
)

// FlagEnd on TSend asks the mux to close the client connection after the message.
const FlagEnd byte = 1

// HeaderSize is the fixed frame header.
const HeaderSize = 32

// Frame is one record in a ring.
type Frame struct {
	Type    byte
	Flags   byte
	Conn    uint64 // client connection id (0 for barriers)
	Seq     uint64 // per-connection sequence number assigned by the mux
	ID      uint64 // mux dispatch id, monotonic across workers (ack/replay)
	Payload []byte
}

// Encode serializes a frame.
func (f Frame) Encode() []byte {
	out := make([]byte, HeaderSize+len(f.Payload))
	out[0], out[1] = f.Type, f.Flags
	binary.LittleEndian.PutUint64(out[8:], f.Conn)
	binary.LittleEndian.PutUint64(out[16:], f.Seq)
	binary.LittleEndian.PutUint64(out[24:], f.ID)
	copy(out[HeaderSize:], f.Payload)
	return out
}

// Decode parses a frame; the payload aliases b.
func Decode(b []byte) (Frame, error) {
	if len(b) < HeaderSize {
		return Frame{}, errors.New("wire: short frame")
	}
	return Frame{Type: b[0], Flags: b[1], Conn: binary.LittleEndian.Uint64(b[8:]), Seq: binary.LittleEndian.Uint64(b[16:]),
		ID: binary.LittleEndian.Uint64(b[24:]), Payload: b[HeaderSize:]}, nil
}

// ConnMeta describes a client connection in TOpen.
type ConnMeta struct {
	Kind string `json:"kind"` // ws, sse, http
	Path string `json:"path"`
}

// Duplex is one end of a worker channel: it pushes into tx, pops from rx and
// uses the control connection to the peer for 1-byte wake-ups in both
// directions (after the handshake nothing else travels on it).
type Duplex struct {
	tx, rx   *ring.Ring
	wake     *net.UnixConn
	push     chan struct{} // 1-slot semaphore serializing pushers (cancellable, unlike a mutex)
	released bool          // guarded by push: rings unmapped, every later Send fails
	buf      [64]byte
	closed   chan struct{}
	once     sync.Once
}

// NewDuplex wraps rings and the connection that carries the wake-ups.
func NewDuplex(tx, rx *ring.Ring, wake *net.UnixConn) *Duplex {
	return &Duplex{tx: tx, rx: rx, wake: wake, push: make(chan struct{}, 1), closed: make(chan struct{})}
}

// ErrClosed reports a channel whose peer or owner went away.
var ErrClosed = errors.New("wire: channel closed")

// MaxPayload is the largest frame payload Send can ever push.
func (d *Duplex) MaxPayload() int { return d.tx.MaxFrame() - HeaderSize }

// Send pushes one frame, waiting (without locks shared with the peer) while
// the ring is full, and wakes the peer if it was parked. It waits for as long
// as the peer is alive; use SendContext where a stuck peer must not block.
func (d *Duplex) Send(f Frame) error { return d.SendContext(context.Background(), f) }

// SendContext is Send bounded by ctx: when the peer stops consuming and the
// ring stays full, it gives up with ctx's error instead of spinning forever.
// A frame is either pushed whole or not at all.
func (d *Duplex) SendContext(ctx context.Context, f Frame) error {
	payload := f.Encode()
	select {
	case d.push <- struct{}{}: // uncontended: never lose to an already expired ctx
	default:
		select {
		case d.push <- struct{}{}:
		case <-d.closed:
			return ErrClosed
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	defer func() { <-d.push }()
	if d.released {
		return ErrClosed
	}
	for spins := 0; ; spins++ {
		select {
		case <-d.closed:
			return ErrClosed
		default:
		}
		wake, err := d.tx.Push(payload)
		if err == nil {
			if wake {
				if _, err := d.wake.Write([]byte{1}); err != nil {
					return ErrClosed
				}
			}
			return nil
		}
		if !errors.Is(err, ring.ErrFull) {
			return err
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		if spins < 64 {
			runtime.Gosched()
		} else {
			time.Sleep(50 * time.Microsecond)
		}
	}
}

// Recv pops the next frame, blocking on the wake connection while the ring is
// empty. It returns ErrClosed when the peer closed its end.
func (d *Duplex) Recv() (Frame, error) {
	for {
		b, err := d.rx.Pop()
		if err != nil {
			return Frame{}, err
		}
		if b == nil {
			d.rx.Park()
			if b, err = d.rx.Pop(); err != nil {
				return Frame{}, err
			}
			if b == nil {
				if _, err := d.wake.Read(d.buf[:]); err != nil {
					return Frame{}, ErrClosed
				}
				continue
			}
			d.rx.Unpark()
		}
		return Decode(b)
	}
}

// RxLen is the number of bytes waiting in the receive ring.
func (d *Duplex) RxLen() int { return d.rx.Len() }

// PeerClosed reports, without blocking or consuming anything, whether the
// peer has closed its end of the wake connection (a zero-byte peek is EOF).
func (d *Duplex) PeerClosed() bool {
	select {
	case <-d.closed:
		return true
	default:
	}
	raw, err := d.wake.SyscallConn()
	if err != nil {
		return true
	}
	gone := false
	var one [1]byte
	_ = raw.Read(func(fd uintptr) bool {
		n, _, rerr := syscall.Recvfrom(int(fd), one[:], syscall.MSG_PEEK|syscall.MSG_DONTWAIT)
		gone = rerr == nil && n == 0 || rerr != nil && rerr != syscall.EAGAIN && rerr != syscall.EWOULDBLOCK && rerr != syscall.EINTR
		return true // never wait for readiness
	})
	return gone
}

// Close releases the rings and the wake connection; a blocked Recv returns.
func (d *Duplex) Close() error {
	d.once.Do(func() {
		close(d.closed)
		_ = d.wake.Close()
	})
	return nil
}

// Release unmaps the rings. Call it after Close and after Recv returned;
// it waits for a Send in progress and makes every later Send fail, so no
// sender can touch the unmapped memory. It is idempotent.
func (d *Duplex) Release() {
	d.push <- struct{}{}
	defer func() { <-d.push }()
	if d.released {
		return
	}
	d.released = true
	_ = d.tx.Close()
	_ = d.rx.Close()
}

// Hello is the first control line of a worker or admin client.
type Hello struct {
	Role  string `json:"role"` // worker, admin
	Proto int    `json:"proto"`
	Slot  string `json:"slot,omitempty"`
	Build string `json:"build,omitempty"`
	PID   int    `json:"pid,omitempty"`
}

// Welcome answers a worker hello; the descriptors ride with it.
type Welcome struct {
	OK    bool   `json:"ok"`
	Code  string `json:"code,omitempty"`
	Bytes int    `json:"ringBytes,omitempty"`
}

// Control is a line-oriented control connection.
type Control struct {
	Conn  *net.UnixConn
	r     *bufio.Reader
	wmu   sync.Mutex
	extra int // bytes that arrived after the descriptor line (ReadWithFiles)
}

// Raw hands the connection over to raw byte use (the Duplex wake channel)
// once the line protocol is finished. It refuses when bytes are already
// buffered past the last line: they would be lost to the new reader.
func (c *Control) Raw() (*net.UnixConn, error) {
	if c.r.Buffered() != 0 || c.extra != 0 {
		return nil, errors.New("wire: data buffered past the control handshake")
	}
	return c.Conn, nil
}

// NewControl wraps a connected Unix socket.
func NewControl(c *net.UnixConn) *Control {
	return &Control{Conn: c, r: bufio.NewReaderSize(c, 16<<10)}
}

// Write sends one JSON line, optionally with descriptors (SCM_RIGHTS).
func (c *Control) Write(v any, files ...*os.File) error {
	line, err := json.Marshal(v)
	if err != nil {
		return err
	}
	line = append(line, '\n')
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if len(files) == 0 {
		_, err = c.Conn.Write(line)
		return err
	}
	fds := make([]int, len(files))
	for i, f := range files {
		fds[i] = int(f.Fd())
	}
	n, oobn, err := c.Conn.WriteMsgUnix(line, syscall.UnixRights(fds...), nil)
	runtime.KeepAlive(files)
	if err != nil {
		return err
	}
	if n != len(line) || oobn == 0 {
		return io.ErrShortWrite
	}
	return nil
}

// Read decodes one JSON line.
func (c *Control) Read(v any) error {
	line, err := c.r.ReadBytes('\n')
	if err != nil {
		return err
	}
	return json.Unmarshal(line, v)
}

// ReadWithFiles reads one JSON line that carries descriptors. It must be the
// first read on the connection (nothing buffered yet), because the
// descriptors arrive with the first byte of the line.
func (c *Control) ReadWithFiles(v any, want int) ([]*os.File, error) {
	if c.r.Buffered() != 0 {
		return nil, errors.New("wire: buffered data before descriptors")
	}
	buf := make([]byte, 16<<10)
	oob := make([]byte, syscall.CmsgSpace(4*want))
	n, oobn, _, _, err := c.Conn.ReadMsgUnix(buf, oob)
	if err != nil {
		return nil, err
	}
	var files []*os.File
	msgs, err := syscall.ParseSocketControlMessage(oob[:oobn])
	if err != nil {
		return nil, err
	}
	for _, m := range msgs {
		fds, err := syscall.ParseUnixRights(&m)
		if err != nil {
			continue
		}
		for _, fd := range fds {
			syscall.CloseOnExec(fd)
			files = append(files, os.NewFile(uintptr(fd), "scm"))
		}
	}
	data := buf[:n]
	nl := -1
	for i, b := range data {
		if b == '\n' {
			nl = i
			break
		}
	}
	if nl < 0 {
		closeAll(files)
		return nil, errors.New("wire: descriptor line too long")
	}
	// Anything after the line belongs to the buffered reader.
	c.extra = len(data) - nl - 1
	c.r = bufio.NewReaderSize(io.MultiReader(bytesReader(data[nl+1:]), c.Conn), 16<<10)
	if err := json.Unmarshal(data[:nl], v); err != nil {
		closeAll(files)
		return nil, err
	}
	if len(files) != want {
		closeAll(files)
		return nil, fmt.Errorf("wire: got %d descriptors, want %d", len(files), want)
	}
	return files, nil
}

func closeAll(files []*os.File) {
	for _, f := range files {
		_ = f.Close()
	}
}

type sliceReader struct{ b []byte }

func (s *sliceReader) Read(p []byte) (int, error) {
	if len(s.b) == 0 {
		return 0, io.EOF
	}
	n := copy(p, s.b)
	s.b = s.b[n:]
	return n, nil
}

func bytesReader(b []byte) io.Reader { return &sliceReader{b: append([]byte(nil), b...)} }

// DialControl connects to a control socket and sends the hello.
func DialControl(ctx context.Context, path string, hello Hello) (*Control, error) {
	var d net.Dialer
	c, err := d.DialContext(ctx, "unix", path)
	if err != nil {
		return nil, err
	}
	ctl := NewControl(c.(*net.UnixConn))
	hello.Proto = Proto
	if err := ctl.Write(hello); err != nil {
		_ = c.Close()
		return nil, err
	}
	return ctl, nil
}
