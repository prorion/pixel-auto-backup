package main

import (
	"errors"
	"fmt"
	"net"
	"strings"
)

// A Wi-Fi phone stores the PC's IPv4 address from pairing. When DHCP gives the PC a new address the
// phone broadcasts a request naming the PC certificate it trusts, and the PC with that certificate
// answers. The answer only says where to look: the phone still requires the pinned certificate.

const discoveryRequest = "AUTOPIXEL-FIND 1 "
const discoveryAnswer = "AUTOPIXEL-HERE 1 "

func discoveryReply(message []byte, pin string, port int) []byte {
	if len(pin) < 20 {
		return nil
	}
	fields := strings.Fields(string(message))
	if len(fields) != 3 || fields[0]+" "+fields[1]+" " != discoveryRequest || fields[2] != pin[:20] {
		return nil
	}
	reply := []byte(fmt.Sprintf("%s%s %d", discoveryAnswer, pin[:20], port))
	if len(reply) > len(message) { // never answer with more than was asked
		return nil
	}
	return reply
}

func answerDiscovery(conn net.PacketConn, pin string, port int) {
	buffer := make([]byte, 512)
	for {
		n, from, err := conn.ReadFrom(buffer)
		if errors.Is(err, net.ErrClosed) {
			return
		}
		if err != nil {
			continue
		}
		if reply := discoveryReply(buffer[:n], pin, port); reply != nil {
			conn.WriteTo(reply, from)
		}
	}
}
