//go:build unix

package events

import "syscall"

func umask(m int) int { return syscall.Umask(m) }
