//go:build !unix

package store

// lockFile is a no-op where flock is unavailable; run admin commands while the server is stopped there.
func lockFile(string) func() { return func() {} }
