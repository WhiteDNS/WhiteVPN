package bridge

import (
	"context"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/v7lthronyx1/filternet/pkg/filternet"
	"github.com/v7lthronyx1/filternet/regions"
)

func TestEmbeddedRegions(t *testing.T) {
	list := Regions()
	if len(list) < 2 {
		t.Fatalf("expected multiple embedded regions, got %v", list)
	}
	irRaw, irCode := regions.Load("ir")
	if irCode != "ir" || len(irRaw) == 0 {
		t.Fatalf("expected embedded ir region, got code=%q len=%d", irCode, len(irRaw))
	}
	if _, err := filternet.ParseRegionConfig(irRaw); err != nil {
		t.Fatalf("embedded ir region invalid: %v", err)
	}
	fbRaw, fbCode := regions.Load("nonexistent")
	if fbCode != "global" || len(fbRaw) == 0 {
		t.Fatalf("expected global fallback, got code=%q len=%d", fbCode, len(fbRaw))
	}
}

func TestPreflightTimeoutReturnsPartialSummary(t *testing.T) {
	mgr := NewManager()
	var progressCount atomic.Int32
	dialFail := func(ctx context.Context, network, addr string) (net.Conn, error) {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-time.After(150 * time.Millisecond):
			return nil, &net.OpError{Op: "dial", Net: network, Err: context.DeadlineExceeded}
		}
	}
	env, err := mgr.RunScan(
		context.Background(),
		ScanRequest{
			ScanID:    "pf-test",
			Preflight: true,
			Region:    "ir",
			Lang:      "fa",
			RedactIP:  true,
			TimeoutMs: 400,
		},
		nil,
		dialFail,
		func(scanID string, p filternet.Progress) {
			if scanID == "pf-test" {
				progressCount.Add(1)
			}
		},
	)
	if err != nil {
		t.Fatalf("preflight should return partial envelope cleanly, got err=%v", err)
	}
	if env == nil || env.Report == nil {
		t.Fatalf("expected report in envelope")
	}
	if env.Report.Region != "ir" {
		t.Fatalf("expected ir region, got %s", env.Report.Region)
	}
	if env.Report.Summary.RootCauseVerdict == "" {
		t.Fatalf("expected summary verdict")
	}
	if env.Report.SHA256Digest == "" {
		t.Fatalf("expected digest")
	}
	if progressCount.Load() == 0 {
		t.Fatalf("expected progress events")
	}
}

func TestCancelActiveScan(t *testing.T) {
	mgr := NewManager()
	canceled := make(chan struct{})
	dialBlock := func(ctx context.Context, network, addr string) (net.Conn, error) {
		<-ctx.Done()
		return nil, ctx.Err()
	}
	go func() {
		time.Sleep(120 * time.Millisecond)
		mgr.Cancel("cancel-me")
		close(canceled)
	}()
	start := time.Now()
	_, _ = mgr.RunScan(
		context.Background(),
		ScanRequest{
			ScanID:    "cancel-me",
			Preflight: true,
			Region:    "global",
			TimeoutMs: 10000,
		},
		nil,
		dialBlock,
		nil,
	)
	<-canceled
	if elapsed := time.Since(start); elapsed > 3*time.Second {
		t.Fatalf("expected fast cancellation, took %s", elapsed)
	}
}

func TestRenderHTMLFile(t *testing.T) {
	rep := &filternet.Report{
		App:            filternet.AppName,
		Brand:          filternet.Brand,
		Author:         filternet.Author,
		Version:        filternet.Version,
		RepoURL:        filternet.RepoURL,
		ReportID:       "FN-TEST-1",
		GeneratedAtUTC: time.Now().UTC().Format(time.RFC3339),
		Region:         "ir",
		Lang:           "fa",
		DNS:            map[string]filternet.DNSResult{},
		DPI:            map[string]filternet.TLSResult{},
		Fastly:         map[string]filternet.FastlyResult{},
	}
	rep.Summary = filternet.BuildDiagnosisSummary(rep)
	raw, err := json.Marshal(rep)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	outPath := filepath.Join(t.TempDir(), "report.html")
	written, err := RenderHTML(RenderHTMLRequest{ReportJSON: string(raw), OutputPath: outPath})
	if err != nil {
		t.Fatalf("RenderHTML failed: %v", err)
	}
	content, err := os.ReadFile(written)
	if err != nil {
		t.Fatalf("read html: %v", err)
	}
	if !strings.Contains(string(content), "FilterNet") {
		t.Fatalf("expected FilterNet branding in rendered HTML")
	}
}

func TestInjectLocalDNS(t *testing.T) {
	irRaw, _ := regions.Load("ir")
	updated := injectLocalDNS(irRaw, "192.168.1.1")
	rc, err := filternet.ParseRegionConfig(updated)
	if err != nil {
		t.Fatalf("ParseRegionConfig failed after injectLocalDNS: %v", err)
	}
	var foundX, foundRR bool
	for _, probe := range rc.ExtraDNSProbes {
		if probe.Key == "android_isp_dns_x" && probe.Server == "192.168.1.1" && probe.QType == 1 {
			foundX = true
		}
		if probe.Key == "android_isp_dns_https_rr" && probe.Server == "192.168.1.1" && probe.QType == 65 {
			foundRR = true
		}
	}
	if !foundX || !foundRR {
		t.Fatalf("expected android_isp_dns probes to be appended, got %+v", rc.ExtraDNSProbes)
	}

	loopbackUnchanged := injectLocalDNS(irRaw, "127.0.0.1")
	if len(loopbackUnchanged) != len(irRaw) {
		t.Fatalf("expected loopback localDNS to be ignored")
	}
	invalidUnchanged := injectLocalDNS(irRaw, "fe80::1")
	if len(invalidUnchanged) != len(irRaw) {
		t.Fatalf("expected IPv6 localDNS to be ignored")
	}
}
