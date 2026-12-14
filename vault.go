package main

import (
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync"
)

var vaultLock sync.Mutex
var invalidKey = errors.New("invalid key")

func keyPath() (string, error) {
	root, e := os.UserCacheDir()
	if e != nil {
		return "", e
	}
	return filepath.Join(root, "Kohaku-Irodori", "Keys", "openai.dat"), nil
}
func saveKey(key string) error {
	vaultLock.Lock()
	defer vaultLock.Unlock()
	if !validKey(key) {
		return invalidKey
	}
	p, e := keyPath()
	if e != nil {
		return e
	}
	b := []byte(key)
	defer clear(b)
	cipher, e := protect(b, true)
	if e != nil {
		return e
	}
	check, e := protect(cipher, false)
	if e != nil {
		return e
	}
	defer clear(check)
	if string(check) != key {
		return invalidKey
	}
	if e = os.MkdirAll(filepath.Dir(p), 0700); e != nil {
		return e
	}
	tmp, e := os.CreateTemp(filepath.Dir(p), "change-")
	if e != nil {
		return e
	}
	defer os.Remove(tmp.Name())
	_, e = tmp.Write(cipher)
	if e == nil {
		e = tmp.Sync()
	}
	cerr := tmp.Close()
	if e != nil {
		return e
	}
	if cerr != nil {
		return cerr
	}
	return os.Rename(tmp.Name(), p)
}
func savedKey() (string, error) {
	vaultLock.Lock()
	defer vaultLock.Unlock()
	p, e := keyPath()
	if e != nil {
		return "", e
	}
	f, e := os.Open(p)
	if e != nil {
		return "", e
	}
	defer f.Close()
	cipher, e := io.ReadAll(io.LimitReader(f, 8193))
	if e != nil || len(cipher) == 0 || len(cipher) > 8192 {
		return "", invalidKey
	}
	plain, e := protect(cipher, false)
	if e != nil {
		return "", e
	}
	defer clear(plain)
	k := string(plain)
	if !validKey(k) {
		return "", invalidKey
	}
	return k, nil
}
func keyStatus() string {
	_, e := savedKey()
	if e == nil {
		return "saved"
	}
	if os.IsNotExist(e) {
		return "empty"
	}
	return "broken"
}
func deleteKey() error {
	vaultLock.Lock()
	defer vaultLock.Unlock()
	p, e := keyPath()
	if e != nil {
		return e
	}
	e = os.Remove(p)
	if os.IsNotExist(e) {
		return nil
	}
	return e
}
