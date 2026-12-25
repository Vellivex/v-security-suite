// SPDX-License-Identifier: AGPL-3.0-only
// Local test process only. No external listener, address discovery or live service.
package main

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/pion/turn/v4"
)

type account struct {
	URLs       []string `json:"urls"`
	Username   string   `json:"username"`
	Credential string   `json:"credential"`
}

const host = "127.0.0.1"
const realm = "fixture.invalid"

// Both control and media sockets bind only to IPv4 loopback. No network
// interface discovery, external candidate or TCP listener is needed.
type localUDP struct{}

func (localUDP) Validate() error { return nil }
func (localUDP) AllocateConn(string, int) (net.Conn, net.Addr, error) {
	return nil, nil, errors.New("TCP disabled")
}
func (localUDP) AllocatePacketConn(network string, port int) (net.PacketConn, net.Addr, error) {
	if (network != "udp4" && network != "udp") || port < 0 || port > 65535 || (port > 0 && port < 1024) {
		return nil, nil, errors.New("unsupported local address")
	}
	conn, err := net.ListenPacket("udp4", fmt.Sprintf("%s:%d", host, port))
	if err != nil {
		return nil, nil, err
	}
	return conn, conn.LocalAddr(), nil
}

func run() error {
	path := os.Getenv("MESSENGER_LOCAL_TURN_FIXTURE")
	if path == "" {
		return errors.New("missing output path")
	}
	control := make(chan os.Signal, 1)
	signal.Notify(control, os.Interrupt, syscall.SIGTERM)
	defer signal.Stop(control)
	conn, err := net.ListenPacket("udp4", host+":0")
	if err != nil {
		return err
	}
	defer conn.Close()
	local := net.ParseIP(host)
	until := time.Now().Add(32 * time.Minute)
	users := make(map[string][]byte)
	peers := make([]account, 2)
	for i := range peers {
		var entropy [28]byte
		if _, err = rand.Read(entropy[:]); err != nil {
			return err
		}
		name := fmt.Sprintf("%d:%s", until.Unix(), hex.EncodeToString(entropy[:8]))
		password := base64.StdEncoding.EncodeToString(entropy[8:])
		users[name] = turn.GenerateAuthKey(name, realm, password)
		peers[i] = account{[]string{"turn:" + conn.LocalAddr().String() + "?transport=udp"}, name, password}
	}
	origin := func(src net.Addr) bool {
		u, ok := src.(*net.UDPAddr)
		return ok && local.Equal(u.IP) && time.Now().Before(until)
	}
	server, err := turn.NewServer(turn.ServerConfig{
		Realm: realm,
		AuthHandler: func(name, zone string, src net.Addr) ([]byte, bool) {
			if zone != realm || !origin(src) {
				return nil, false
			}
			key, ok := users[name]
			return key, ok
		},
		PacketConnConfigs: []turn.PacketConnConfig{{
			PacketConn:            conn,
			RelayAddressGenerator: localUDP{},
			PermissionHandler:     func(src net.Addr, peer net.IP) bool { return origin(src) && local.Equal(peer) },
		}},
	})
	if err != nil {
		return err
	}
	defer server.Close()
	file, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return err
	}
	defer os.Remove(path)
	err = json.NewEncoder(file).Encode(peers)
	if closeErr := file.Close(); closeErr != nil {
		return closeErr
	}
	if err != nil {
		return err
	}
	fmt.Println("READY")
	select {
	case <-control:
		return nil
	case <-time.After(time.Until(until)):
		return errors.New("fixture expired")
	}
}
func main() {
	if run() != nil {
		fmt.Fprintln(os.Stderr, "Local media fixture did not complete")
		os.Exit(1)
	}
}
