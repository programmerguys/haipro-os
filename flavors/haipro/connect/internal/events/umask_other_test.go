//go:build !unix

package events

func umask(m int) int { return m }
