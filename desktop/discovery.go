package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"time"
)

const (
	DiscoveryPort      = 53318
	MulticastGroupAddr = "224.0.0.167:53318"
)

type Discovery struct {
	app          *App
	port         int
	conn         *net.UDPConn
	multicastCon *net.UDPConn
}

func NewDiscovery(app *App, discoveryPort int) *Discovery {
	return &Discovery{
		app:  app,
		port: discoveryPort,
	}
}

func (d *Discovery) Start(ctx context.Context) {
	lc := net.ListenConfig{Control: setSocketReuseAddr}

	// Listen on UDP broadcast / unicast
	if pc, err := lc.ListenPacket(ctx, "udp4", fmt.Sprintf(":%d", d.port)); err == nil {
		if uc, ok := pc.(*net.UDPConn); ok {
			d.conn = uc
			go d.readLoop(ctx, uc)
		}
	}

	// Also join multicast group on default interface (best effort)
	if gaddr, err := net.ResolveUDPAddr("udp4", fmt.Sprintf("224.0.0.167:%d", d.port)); err == nil {
		if mc, err := net.ListenMulticastUDP("udp4", nil, gaddr); err == nil {
			d.multicastCon = mc
			_ = mc.SetReadBuffer(262144)
			go d.readLoop(ctx, mc)
		}
	}

	// Immediate burst + periodic heartbeat
	d.BroadcastHello()
	go func() {
		ticker := time.NewTicker(2500 * time.Millisecond)
		expireTicker := time.NewTicker(3 * time.Second)
		defer ticker.Stop()
		defer expireTicker.Stop()
		for {
			select {
			case <-ctx.Done():
				d.BroadcastBye()
				if d.conn != nil {
					_ = d.conn.Close()
				}
				if d.multicastCon != nil {
					_ = d.multicastCon.Close()
				}
				return
			case <-ticker.C:
				d.BroadcastHello()
			case <-expireTicker.C:
				if d.app.store.ExpirePeers(10 * time.Second) {
					d.app.broadcastSSE(map[string]any{"type": "peers", "peers": d.app.store.ListPeers()})
				}
			}
		}
	}()
}

func (d *Discovery) readLoop(ctx context.Context, conn *net.UDPConn) {
	buf := make([]byte, 8192)
	for {
		n, raddr, err := conn.ReadFromUDP(buf)
		if err != nil {
			select {
			case <-ctx.Done():
				return
			default:
				time.Sleep(200 * time.Millisecond)
				continue
			}
		}
		var pkt DiscoveryPacket
		if json.Unmarshal(buf[:n], &pkt) != nil {
			continue
		}
		cfg := d.app.store.Config()
		if pkt.DeviceID == "" || pkt.DeviceID == cfg.DeviceID {
			continue
		}

		if pkt.Type == "bye" {
			if d.app.store.MarkPeerOffline(pkt.DeviceID) {
				d.app.broadcastSSE(map[string]any{"type": "peers", "peers": d.app.store.ListPeers()})
			}
			continue
		}

		if pkt.Type == "hello" && pkt.Port > 0 {
			peer := Peer{
				DeviceID:       pkt.DeviceID,
				Name:           pkt.Name,
				Platform:       pkt.Platform,
				IP:             raddr.IP.String(),
				Port:           pkt.Port,
				ArchiveEnabled: pkt.ArchiveEnabled,
			}
			changed, newlyOnline := d.app.store.UpsertPeer(peer)
			if changed {
				d.app.broadcastSSE(map[string]any{"type": "peers", "peers": d.app.store.ListPeers()})
			}
			if newlyOnline {
				// Fast unicast hello back so both devices see each other immediately
				go d.sendUnicastHello(raddr.IP.String())
				// Bidirectional public room sync: pull any "所有人" messages sent while we were offline
				go d.app.syncPublicFromPeer(peer)
			}
		}
	}
}

func (d *Discovery) buildPacket(pktType string) []byte {
	cfg := d.app.store.Config()
	pkt := DiscoveryPacket{
		Type:           pktType,
		Version:        1,
		DeviceID:       cfg.DeviceID,
		Name:           cfg.Name,
		Platform:       cfg.Platform,
		Port:           cfg.Port,
		ArchiveEnabled: cfg.ArchiveEnabled,
	}
	b, _ := json.Marshal(pkt)
	return b
}

func (d *Discovery) sendUnicastHello(ip string) {
	data := d.buildPacket("hello")
	addr, err := net.ResolveUDPAddr("udp4", fmt.Sprintf("%s:%d", ip, d.port))
	if err != nil {
		return
	}
	if d.conn != nil {
		_, _ = d.conn.WriteToUDP(data, addr)
		return
	}
	if c, err := net.DialUDP("udp4", nil, addr); err == nil {
		_, _ = c.Write(data)
		_ = c.Close()
	}
}

func (d *Discovery) BroadcastHello() {
	d.broadcastPayload(d.buildPacket("hello"))
}

func (d *Discovery) BroadcastBye() {
	d.broadcastPayload(d.buildPacket("bye"))
}

func (d *Discovery) broadcastPayload(data []byte) {
	targets := map[string]bool{
		fmt.Sprintf("224.0.0.167:%d", d.port):     true,
		fmt.Sprintf("255.255.255.255:%d", d.port): true,
		fmt.Sprintf("127.0.0.1:%d", d.port):       true, // allows local multi-instance testing
	}

	ifaces, err := net.Interfaces()
	if err == nil {
		for _, iface := range ifaces {
			if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
				continue
			}
			addrs, err := iface.Addrs()
			if err != nil {
				continue
			}
			for _, a := range addrs {
				ipnet, ok := a.(*net.IPNet)
				if !ok {
					continue
				}
				ip4 := ipnet.IP.To4()
				if ip4 == nil || len(ipnet.Mask) != 4 {
					continue
				}
				// Skip Clash fake-ip 198.18.x.x range
				if ip4[0] == 198 && (ip4[1] == 18 || ip4[1] == 19) {
					continue
				}
				bcast := make(net.IP, 4)
				for i := 0; i < 4; i++ {
					bcast[i] = ip4[i] | ^ipnet.Mask[i]
				}
				targets[fmt.Sprintf("%s:%d", bcast.String(), d.port)] = true
			}
		}
	}

	for target := range targets {
		addr, err := net.ResolveUDPAddr("udp4", target)
		if err != nil {
			continue
		}
		if d.conn != nil {
			_, _ = d.conn.WriteToUDP(data, addr)
		} else if c, err := net.DialUDP("udp4", nil, addr); err == nil {
			_, _ = c.Write(data)
			_ = c.Close()
		}
	}
}
