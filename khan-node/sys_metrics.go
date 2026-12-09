package main

import (
	"bufio"
	"os"
	"os/exec"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

type sysSampler struct {
	mu          sync.Mutex
	prevCPUWork uint64
	prevCPUTot  uint64
	prevNetUp   uint64
	prevNetDown uint64
	prevNetAt   time.Time
	xrayBin     string
	xrayVersion string
}

func newSysSampler(xrayBin string) *sysSampler {
	s := &sysSampler{xrayBin: xrayBin}
	s.refreshXrayVersion()
	s.sampleCPU()
	s.sampleNet()
	return s
}

func (s *sysSampler) refreshXrayVersion() {
	if s.xrayBin == "" {
		return
	}
	out, err := exec.Command(s.xrayBin, "version").Output()
	if err != nil {
		return
	}
	first := strings.SplitN(strings.TrimSpace(string(out)), "\n", 2)[0]
	// "Xray 26.11.9 (Xray, Penetrates Everything.) ..."
	fields := strings.Fields(first)
	if len(fields) >= 2 && strings.EqualFold(fields[0], "Xray") {
		s.xrayVersion = fields[1]
	}
}

func (s *sysSampler) sampleCPU() float64 {
	if runtime.GOOS != "linux" {
		return 0
	}
	f, err := os.Open("/proc/stat")
	if err != nil {
		return 0
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	if !sc.Scan() {
		return 0
	}
	fields := strings.Fields(sc.Text())
	if len(fields) < 5 || fields[0] != "cpu" {
		return 0
	}
	var vals []uint64
	var total uint64
	for _, fld := range fields[1:] {
		v, _ := strconv.ParseUint(fld, 10, 64)
		vals = append(vals, v)
		total += v
	}
	idle := vals[3]
	if len(vals) > 4 {
		idle += vals[4] // iowait
	}
	work := total - idle

	var pct float64
	if s.prevCPUTot > 0 && total > s.prevCPUTot {
		dTot := float64(total - s.prevCPUTot)
		dWork := float64(work - s.prevCPUWork)
		if dWork >= 0 && dTot > 0 {
			pct = (dWork / dTot) * 100.0
		}
	}
	s.prevCPUTot = total
	s.prevCPUWork = work
	return pct
}

func readUintFile(p string) (uint64, bool) {
	b, err := os.ReadFile(p)
	if err != nil {
		return 0, false
	}
	s := strings.TrimSpace(string(b))
	if s == "" || s == "max" {
		return 0, false
	}
	v, err := strconv.ParseUint(s, 10, 64)
	if err != nil {
		return 0, false
	}
	return v, true
}

func (s *sysSampler) sampleMem() (current, total uint64) {
	if runtime.GOOS != "linux" {
		return 0, 1
	}
	// Prefer cgroup v2 container memory quota (accurate inside LXC containers like khan).
	if maxB, ok := readUintFile("/sys/fs/cgroup/memory.max"); ok && maxB > 0 && maxB < (1<<50) {
		if curB, ok2 := readUintFile("/sys/fs/cgroup/memory.current"); ok2 {
			return curB, maxB
		}
	}
	// Fallback to /proc/meminfo
	f, err := os.Open("/proc/meminfo")
	if err != nil {
		return 0, 0
	}
	defer f.Close()
	var memTotal, memAvail uint64
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := sc.Text()
		if strings.HasPrefix(line, "MemTotal:") {
			fields := strings.Fields(line)
			if len(fields) >= 2 {
				v, _ := strconv.ParseUint(fields[1], 10, 64)
				memTotal = v * 1024
			}
		} else if strings.HasPrefix(line, "MemAvailable:") {
			fields := strings.Fields(line)
			if len(fields) >= 2 {
				v, _ := strconv.ParseUint(fields[1], 10, 64)
				memAvail = v * 1024
			}
		}
	}
	if memTotal >= memAvail {
		return memTotal - memAvail, memTotal
	}
	return 0, memTotal
}

func (s *sysSampler) sampleUptime() uint64 {
	if runtime.GOOS != "linux" {
		return 0
	}
	b, err := os.ReadFile("/proc/uptime")
	if err != nil {
		return 0
	}
	fields := strings.Fields(string(b))
	if len(fields) == 0 {
		return 0
	}
	f, err := strconv.ParseFloat(fields[0], 64)
	if err != nil || f < 0 {
		return 0
	}
	return uint64(f)
}

func (s *sysSampler) sampleNet() (upRate, downRate uint64) {
	if runtime.GOOS != "linux" {
		return 0, 0
	}
	f, err := os.Open("/proc/net/dev")
	if err != nil {
		return 0, 0
	}
	defer f.Close()
	var rxTotal, txTotal uint64
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		idx := strings.IndexByte(line, ':')
		if idx < 0 {
			continue
		}
		iface := strings.TrimSpace(line[:idx])
		if iface == "lo" || strings.HasPrefix(iface, "docker") || strings.HasPrefix(iface, "veth") {
			continue
		}
		fields := strings.Fields(line[idx+1:])
		if len(fields) < 9 {
			continue
		}
		rx, _ := strconv.ParseUint(fields[0], 10, 64)
		tx, _ := strconv.ParseUint(fields[8], 10, 64)
		rxTotal += rx
		txTotal += tx
	}
	now := time.Now()
	if !s.prevNetAt.IsZero() {
		dt := now.Sub(s.prevNetAt).Seconds()
		if dt > 0.2 {
			if txTotal >= s.prevNetUp {
				upRate = uint64(float64(txTotal-s.prevNetUp) / dt)
			}
			if rxTotal >= s.prevNetDown {
				downRate = uint64(float64(rxTotal-s.prevNetDown) / dt)
			}
		}
	}
	s.prevNetUp = txTotal
	s.prevNetDown = rxTotal
	s.prevNetAt = now
	return upRate, downRate
}

func (s *sysSampler) xrayRunning() (string, string) {
	if runtime.GOOS != "linux" {
		return "running", ""
	}
	// Check /proc for an xray process directly (zero subprocess fork!)
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return "error", err.Error()
	}
	for _, e := range entries {
		if !e.IsDir() {
			continue
		}
		if _, err := strconv.Atoi(e.Name()); err != nil {
			continue
		}
		comm, err := os.ReadFile("/proc/" + e.Name() + "/comm")
		if err == nil && strings.TrimSpace(string(comm)) == "xray" {
			return "running", ""
		}
	}
	return "stop", "xray process not running"
}

func (s *sysSampler) Snapshot(guid string) map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	cpuPct := s.sampleCPU()
	curMem, totMem := s.sampleMem()
	uptime := s.sampleUptime()
	upRate, downRate := s.sampleNet()
	xState, xErr := s.xrayRunning()
	if s.xrayVersion == "" {
		s.refreshXrayVersion()
	}
	return map[string]any{
		"cpu": cpuPct,
		"mem": map[string]uint64{
			"current": curMem,
			"total":   totMem,
		},
		"xray": map[string]string{
			"version":  s.xrayVersion,
			"state":    xState,
			"errorMsg": xErr,
		},
		"panelVersion": "3.12.0-khan-lite",
		"panelGuid":    guid,
		"uptime":       uptime,
		"netIO": map[string]uint64{
			"up":   upRate,
			"down": downRate,
		},
	}
}
