// Package password hashes and checks the passwords of the email login as Better Auth does (@better-auth/utils/password):
// scrypt with N 16384, r 16, p 1 and 64 bytes, written as "<salt in hex>:<key in hex>". The salt goes into scrypt as its
// hex text, and the password in its NFKC form.
package password

import (
	"context"
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"math/bits"
	"strings"

	"golang.org/x/text/unicode/norm"
)

const (
	costN     = 16384
	blockR    = 16
	keyLength = 64
)

// slots bounds the hashes made at once: each needs 32 MB (128 * N * r) and a core. It is the size of libuv's thread
// pool, on which Node.js runs them.
var slots = make(chan struct{}, 4)

// errHash is a stored hash that is not of this form, for which Better Auth throws.
var errHash = errors.New("password: invalid password hash")

// Hash is hashPassword: the hash of password under a new random salt. It fails only when ctx ends before its turn comes.
func Hash(ctx context.Context, password string) (string, error) {
	random := make([]byte, 16)
	if _, err := rand.Read(random); err != nil {
		return "", err
	}
	salt := hex.EncodeToString(random)
	made, err := key(ctx, password, salt)
	if err != nil {
		return "", err
	}
	return salt + ":" + hex.EncodeToString(made), nil
}

// Verify is verifyPassword: whether password is the one hash was made of.
func Verify(ctx context.Context, hash, password string) (bool, error) {
	parts := strings.Split(hash, ":")
	if len(parts) < 2 || parts[0] == "" || parts[1] == "" {
		return false, errHash
	}
	made, err := key(ctx, password, parts[0])
	if err != nil {
		return false, err
	}
	return subtle.ConstantTimeCompare([]byte(hex.EncodeToString(made)), []byte(parts[1])) == 1, nil
}

func key(ctx context.Context, password, salt string) ([]byte, error) {
	select {
	case slots <- struct{}{}:
		defer func() { <-slots }()
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	return scrypt(norm.NFKC.String(password), []byte(salt))
}

// scrypt is RFC 7914's scrypt with the costs above and p 1. The standard library has none, and the backend takes no
// module for the logins.
func scrypt(password string, salt []byte) ([]byte, error) {
	const words = 32 * blockR
	block, err := pbkdf2.Key(sha256.New, password, salt, 1, 4*words)
	if err != nil {
		return nil, err
	}
	x, y := make([]uint32, words), make([]uint32, words)
	for i := range x {
		x[i] = binary.LittleEndian.Uint32(block[4*i:])
	}
	v := make([]uint32, costN*words)
	for i := 0; i < costN; i++ {
		copy(v[i*words:], x)
		blockMix(y, x)
		x, y = y, x
	}
	for i := 0; i < costN; i++ {
		j := int(x[words-16]&(costN-1)) * words
		for k, w := range v[j : j+words] {
			x[k] ^= w
		}
		blockMix(y, x)
		x, y = y, x
	}
	for i, w := range x {
		binary.LittleEndian.PutUint32(block[4*i:], w)
	}
	return pbkdf2.Key(sha256.New, password, block, 1, keyLength)
}

// blockMix is scryptBlockMix: in and out hold 2r blocks of 16 words, the even ones of the output first.
func blockMix(out, in []uint32) {
	var x [16]uint32
	copy(x[:], in[len(in)-16:])
	for i := 0; i < 2*blockR; i++ {
		for k := range x {
			x[k] ^= in[16*i+k]
		}
		salsa8(&x)
		at := 16 * (i / 2)
		if i%2 == 1 {
			at += 16 * blockR
		}
		copy(out[at:at+16], x[:])
	}
}

// salsa8 is the Salsa20/8 core.
func salsa8(b *[16]uint32) {
	x := *b
	quarter := func(a, b, c, d int) {
		x[b] ^= bits.RotateLeft32(x[a]+x[d], 7)
		x[c] ^= bits.RotateLeft32(x[b]+x[a], 9)
		x[d] ^= bits.RotateLeft32(x[c]+x[b], 13)
		x[a] ^= bits.RotateLeft32(x[d]+x[c], 18)
	}
	for i := 0; i < 4; i++ {
		quarter(0, 4, 8, 12)
		quarter(5, 9, 13, 1)
		quarter(10, 14, 2, 6)
		quarter(15, 3, 7, 11)
		quarter(0, 1, 2, 3)
		quarter(5, 6, 7, 4)
		quarter(10, 11, 8, 9)
		quarter(15, 12, 13, 14)
	}
	for i := range b {
		b[i] += x[i]
	}
}
