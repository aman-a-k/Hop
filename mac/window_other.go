//go:build !darwin

package main

func runWindow(*Config, func() (*Config, error)) error {
	return errNoWindow
}
