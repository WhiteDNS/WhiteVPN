package bridge

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/v7lthronyx1/filternet/pkg/filternet"
	"github.com/v7lthronyx1/filternet/regions"
)

// ScanRequest mirrors the JSON payload sent from Kotlin via Core.invokeAction.
type ScanRequest struct {
	ScanID         string `json:"scanId"`
	Preflight      bool   `json:"preflight"`
	Quick          bool   `json:"quick"`
	SkipSpeedtest  bool   `json:"skipSpeedtest"`
	Region         string `json:"region"`
	Lang           string `json:"lang"`
	RedactIP       bool   `json:"redactIp"`
	TimeoutMs      int64  `json:"timeoutMs"`
	InterfaceName  string `json:"interfaceName"`
	LocalDNS       string `json:"localDns"`
	OutputHTMLPath string `json:"outputHtmlPath"`
	CacheDir       string `json:"cacheDir"`
	OperatorLabel  string `json:"operatorLabel"`
}

// ScanEnvelope wraps the FilterNet report with bridge metadata.
type ScanEnvelope struct {
	ScanID  string            `json:"scanId"`
	Partial bool              `json:"partial"`
	Error   string            `json:"error,omitempty"`
	Report  *filternet.Report `json:"report,omitempty"`
}

// RenderHTMLRequest renders an existing FilterNet report JSON into an offline HTML file.
type RenderHTMLRequest struct {
	ReportJSON string `json:"reportJson"`
	OutputPath string `json:"outputPath"`
}

// ProgressFunc receives live scan stage updates.
type ProgressFunc func(scanID string, p filternet.Progress)

// Manager tracks cancellable scans so Kotlin can cancel safely on disconnect or UI close.
type Manager struct {
	mu      sync.Mutex
	cancels map[string]context.CancelFunc
}

// NewManager creates an empty scan manager.
func NewManager() *Manager {
	return &Manager{cancels: make(map[string]context.CancelFunc)}
}

// Cancel stops a specific scan by ID, or all active scans when scanID is empty.
func (m *Manager) Cancel(scanID string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	if strings.TrimSpace(scanID) == "" {
		for id, cancel := range m.cancels {
			cancel()
			delete(m.cancels, id)
		}
		return true
	}
	if cancel, ok := m.cancels[scanID]; ok {
		cancel()
		delete(m.cancels, scanID)
		return true
	}
	return false
}

func (m *Manager) register(scanID string, cancel context.CancelFunc) {
	if scanID == "" {
		return
	}
	m.mu.Lock()
	if prev, ok := m.cancels[scanID]; ok {
		prev()
	}
	m.cancels[scanID] = cancel
	m.mu.Unlock()
}

func (m *Manager) unregister(scanID string) {
	if scanID == "" {
		return
	}
	m.mu.Lock()
	delete(m.cancels, scanID)
	m.mu.Unlock()
}

// Regions returns all embedded region codes.
func Regions() []string {
	return regions.List()
}

// RenderHTML renders a serialized FilterNet report into an HTML file on disk.
func RenderHTML(req RenderHTMLRequest) (string, error) {
	if strings.TrimSpace(req.ReportJSON) == "" {
		return "", fmt.Errorf("reportJson is required")
	}
	var rep filternet.Report
	if err := json.Unmarshal([]byte(req.ReportJSON), &rep); err != nil {
		return "", fmt.Errorf("parse reportJson: %w", err)
	}
	return filternet.RenderHTMLFile(&rep, req.OutputPath)
}

// RunScan executes either a fast pre-flight probe or a full FilterNet audit.
func (m *Manager) RunScan(
	parent context.Context,
	req ScanRequest,
	protector func(uintptr) error,
	customDial func(context.Context, string, string) (net.Conn, error),
	onProgress ProgressFunc,
) (*ScanEnvelope, error) {
	if parent == nil {
		parent = context.Background()
	}
	lang := req.Lang
	if lang != "en" && lang != "fa" {
		lang = "fa"
	}
	regionBytes, resolvedRegion := regions.Load(req.Region)
	regionBytes = injectLocalDNS(regionBytes, req.LocalDNS)

	// Android 11+ SELinux forbids netlink interface enumeration (net.InterfaceByName)
	// and SO_BINDTODEVICE inside unprivileged app processes. Sockets already bypass
	// the VPN TUN via SocketProtector (VpnService.protect) and use the physical route.
	ifaceName := strings.TrimSpace(req.InterfaceName)
	if runtime.GOOS == "android" {
		ifaceName = ""
	}

	timeout := time.Duration(req.TimeoutMs) * time.Millisecond
	if timeout <= 0 {
		if req.Preflight {
			timeout = 4500 * time.Millisecond
		} else if req.Quick {
			timeout = 30 * time.Second
		} else {
			timeout = 75 * time.Second
		}
	}

	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()
	if req.ScanID != "" {
		m.register(req.ScanID, cancel)
		defer m.unregister(req.ScanID)
	}

	opts := filternet.Options{
		OutputHTMLPath:    req.OutputHTMLPath,
		WriteHTML:         strings.TrimSpace(req.OutputHTMLPath) != "",
		Lang:              lang,
		Region:            resolvedRegion,
		RegionConfigJSON:  regionBytes,
		CacheDir:          req.CacheDir,
		InterfaceName:     ifaceName,
		RedactIP:          req.RedactIP,
		Quick:             req.Quick || req.Preflight,
		SkipSpeedtest:     req.SkipSpeedtest || req.Preflight,
		OperatorLabel:     req.OperatorLabel,
		SocketProtector:   protector,
		CustomDialContext: customDial,
		OnProgress: func(p filternet.Progress) {
			if onProgress != nil {
				onProgress(req.ScanID, p)
			}
		},
	}

	if req.Preflight {
		rep, partial, err := runPreflight(ctx, opts)
		env := &ScanEnvelope{ScanID: req.ScanID, Partial: partial, Report: rep}
		if err != nil {
			env.Error = err.Error()
		}
		return env, err
	}

	rep, err := filternet.Run(ctx, opts)
	if err != nil {
		env := &ScanEnvelope{
			ScanID:  req.ScanID,
			Partial: rep != nil || ctx.Err() != nil,
			Error:   err.Error(),
			Report:  rep,
		}
		return env, err
	}
	return &ScanEnvelope{ScanID: req.ScanID, Partial: false, Report: rep}, nil
}

func runPreflight(ctx context.Context, opts filternet.Options) (*filternet.Report, bool, error) {
	pn, err := filternet.NewProbeNet(opts.InterfaceName, opts.SourceIP, opts.SocketProtector, opts.CustomDialContext)
	if err != nil {
		return nil, false, err
	}
	emit := func(stage string, pct int, detail string) {
		if opts.OnProgress != nil {
			opts.OnProgress(filternet.Progress{Stage: stage, Percent: pct, Detail: detail})
		}
	}
	now := time.Now().UTC()
	srcDisplay := "default"
	if pn.SourceIP != nil {
		srcDisplay = pn.SourceIP.String()
		if opts.RedactIP {
			srcDisplay = filternet.RedactIP(srcDisplay)
		}
	}
	rc, rcSrc := filternet.LoadRegionConfig(ctx, pn, opts)
	rep := &filternet.Report{
		App:                filternet.AppName,
		Brand:              filternet.Brand,
		Author:             filternet.Author,
		Version:            filternet.Version,
		RepoURL:            filternet.RepoURL,
		ReportID:           fmt.Sprintf("FN-PF-%d", now.UnixMilli()),
		GeneratedAtUTC:     now.Format(time.RFC3339),
		OS:                 runtime.GOOS,
		Arch:               runtime.GOARCH,
		Interface:          pn.InterfaceName,
		SourceIP:           srcDisplay,
		OperatorLabel:      opts.OperatorLabel,
		Region:             rc.Region,
		RegionLabelEN:      rc.LabelEN,
		RegionLabelFA:      rc.LabelFA,
		RegionConfigSource: rcSrc,
		Lang:               opts.Lang,
		Redacted:           opts.RedactIP,
		DNS:                make(map[string]filternet.DNSResult),
		DPI:                make(map[string]filternet.TLSResult),
	}

	emit("probes", 15, "Checking DNS, DoH, DoT, and QUIC/UDP reachability")
	var mu sync.Mutex
	var wg sync.WaitGroup
	wg.Add(3)

	go func() {
		defer wg.Done()
		dnsRes := filternet.RunDNSChecks(ctx, pn, rc.ExtraDNSProbes...)
		mu.Lock()
		rep.DNS = dnsRes
		mu.Unlock()
	}()

	go func() {
		defer wg.Done()
		protoRes := filternet.RunProtocolChecks(ctx, pn)
		mu.Lock()
		rep.Protocols = protoRes
		mu.Unlock()
	}()

	go func() {
		defer wg.Done()
		emit("dpi", 45, "Fingerprinting SNI DPI, fragment, and ECH behavior")
		dpiMap, httpBlk, cfHTTPS := filternet.RunDPIChecksWithRegion(ctx, pn, rc)
		mu.Lock()
		rep.DPI = dpiMap
		rep.HTTPBlock = httpBlk
		rep.HTTPSStatus = cfHTTPS
		mu.Unlock()
	}()

	done := make(chan struct{})
	go func() {
		wg.Wait()
		close(done)
	}()

	partial := false
	select {
	case <-done:
	case <-ctx.Done():
		partial = true
		select {
		case <-done:
		case <-time.After(350 * time.Millisecond):
		}
	}

	emit("analyze", 90, "Summarizing ISP censorship fingerprint")
	mu.Lock()
	rep.Summary = filternet.BuildDiagnosisSummary(rep)
	canonicalBytes, _ := json.Marshal(rep)
	sum := sha256.Sum256(canonicalBytes)
	rep.SHA256Digest = hex.EncodeToString(sum[:])
	mu.Unlock()
	emit("done", 100, "Pre-flight complete")
	return rep, partial, nil
}

func injectLocalDNS(regionBytes []byte, localDNS string) []byte {
	trimmed := strings.TrimSpace(localDNS)
	if trimmed == "" || len(regionBytes) == 0 {
		return regionBytes
	}
	parsed := net.ParseIP(trimmed)
	if parsed == nil || parsed.To4() == nil || parsed.IsLoopback() {
		return regionBytes
	}
	ip4 := parsed.To4().String()
	rc, err := filternet.ParseRegionConfig(regionBytes)
	if err != nil {
		return regionBytes
	}
	rc.ExtraDNSProbes = append(rc.ExtraDNSProbes,
		filternet.DNSProbeSpec{
			Key:    "android_isp_dns_x",
			Server: ip4,
			Port:   53,
			Proto:  "udp",
			Domain: "x.com",
			QType:  1,
		},
		filternet.DNSProbeSpec{
			Key:    "android_isp_dns_https_rr",
			Server: ip4,
			Port:   53,
			Proto:  "udp",
			Domain: "cloudflare.com",
			QType:  65,
		},
	)
	updated, mErr := json.Marshal(rc)
	if mErr != nil {
		return regionBytes
	}
	return updated
}
