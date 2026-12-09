package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net/http"
	"time"
)

// Minimal zero-dependency Xray StatsService gRPC-over-h2c client using Go 1.24+
// stdlib http.Protocols.SetUnencryptedHTTP2(true).

type xrayStat struct {
	Name  string
	Value int64
}

type xrayStatsClient struct {
	addr   string
	client *http.Client
}

func newXrayStatsClient(addr string) *xrayStatsClient {
	p := new(http.Protocols)
	p.SetUnencryptedHTTP2(true)
	tr := &http.Transport{
		Protocols: p,
	}
	return &xrayStatsClient{
		addr: addr,
		client: &http.Client{
			Transport: tr,
			Timeout:   2 * time.Second,
		},
	}
}

func (c *xrayStatsClient) QueryStats(ctx context.Context, pattern string, reset bool) ([]xrayStat, error) {
	if c.addr == "" {
		return nil, nil
	}
	payload := encodeQueryStatsRequest(pattern, reset)
	frame := make([]byte, 5+len(payload))
	frame[0] = 0 // uncompressed
	binary.BigEndian.PutUint32(frame[1:5], uint32(len(payload)))
	copy(frame[5:], payload)

	url := "http://" + c.addr + "/xray.app.stats.command.StatsService/QueryStats"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(frame))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/grpc")
	req.Header.Set("TE", "trailers")

	resp, err := c.client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("grpc http status %d", resp.StatusCode)
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		return nil, err
	}
	if grpcStatus := resp.Trailer.Get("Grpc-Status"); grpcStatus != "" && grpcStatus != "0" {
		return nil, fmt.Errorf("grpc status %s: %s", grpcStatus, resp.Trailer.Get("Grpc-Message"))
	}
	if len(raw) < 5 {
		return nil, nil
	}
	msgLen := int(binary.BigEndian.Uint32(raw[1:5]))
	if 5+msgLen > len(raw) {
		return nil, fmt.Errorf("truncated grpc frame: want %d got %d", 5+msgLen, len(raw))
	}
	return decodeQueryStatsResponse(raw[5 : 5+msgLen])
}

func encodeQueryStatsRequest(pattern string, reset bool) []byte {
	var buf []byte
	if pattern != "" {
		buf = append(buf, (1<<3)|2) // field 1, bytes
		buf = binary.AppendUvarint(buf, uint64(len(pattern)))
		buf = append(buf, pattern...)
	}
	if reset {
		buf = append(buf, (2<<3)|0, 1) // field 2, bool true
	}
	return buf
}

func decodeQueryStatsResponse(b []byte) ([]xrayStat, error) {
	var out []xrayStat
	i := 0
	for i < len(b) {
		tag, n := binary.Uvarint(b[i:])
		if n <= 0 {
			return nil, fmt.Errorf("invalid protobuf tag")
		}
		i += n
		fieldNum := tag >> 3
		wireType := tag & 7
		switch wireType {
		case 0: // varint
			_, vn := binary.Uvarint(b[i:])
			if vn <= 0 {
				return nil, fmt.Errorf("invalid varint")
			}
			i += vn
		case 1: // 64-bit
			i += 8
		case 2: // length-delimited
			l, ln := binary.Uvarint(b[i:])
			if ln <= 0 || i+ln+int(l) > len(b) {
				return nil, fmt.Errorf("invalid length-delimited field")
			}
			i += ln
			sub := b[i : i+int(l)]
			i += int(l)
			if fieldNum == 1 {
				st, err := decodeStat(sub)
				if err != nil {
					return nil, err
				}
				out = append(out, st)
			}
		case 5: // 32-bit
			i += 4
		default:
			return nil, fmt.Errorf("unsupported wire type %d", wireType)
		}
		if i > len(b) {
			return nil, fmt.Errorf("protobuf overflow")
		}
	}
	return out, nil
}

func decodeStat(b []byte) (xrayStat, error) {
	var st xrayStat
	i := 0
	for i < len(b) {
		tag, n := binary.Uvarint(b[i:])
		if n <= 0 {
			return st, fmt.Errorf("invalid stat tag")
		}
		i += n
		fieldNum := tag >> 3
		wireType := tag & 7
		switch wireType {
		case 0:
			v, vn := binary.Uvarint(b[i:])
			if vn <= 0 {
				return st, fmt.Errorf("invalid stat varint")
			}
			i += vn
			if fieldNum == 2 {
				st.Value = int64(v)
			}
		case 2:
			l, ln := binary.Uvarint(b[i:])
			if ln <= 0 || i+ln+int(l) > len(b) {
				return st, fmt.Errorf("invalid stat bytes")
			}
			i += ln
			if fieldNum == 1 {
				st.Name = string(b[i : i+int(l)])
			}
			i += int(l)
		case 1:
			i += 8
		case 5:
			i += 4
		default:
			return st, fmt.Errorf("unsupported stat wire type %d", wireType)
		}
	}
	return st, nil
}
