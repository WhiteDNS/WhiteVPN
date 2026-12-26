package regions

import (
	"embed"
	"sort"
	"strings"
)

//go:embed *.json
var embeddedFS embed.FS

// Load returns the embedded JSON bytes for a region code, falling back to global.json.
func Load(code string) ([]byte, string) {
	normalized := strings.ToLower(strings.TrimSpace(code))
	if normalized == "" {
		normalized = "global"
	}
	if data, err := embeddedFS.ReadFile(normalized + ".json"); err == nil && len(data) > 0 {
		return data, normalized
	}
	data, _ := embeddedFS.ReadFile("global.json")
	return data, "global"
}

// List returns the sorted list of embedded region codes.
func List() []string {
	entries, err := embeddedFS.ReadDir(".")
	if err != nil {
		return []string{"global"}
	}
	codes := make([]string, 0, len(entries))
	for _, entry := range entries {
		name := entry.Name()
		if entry.IsDir() || !strings.HasSuffix(name, ".json") {
			continue
		}
		codes = append(codes, strings.TrimSuffix(name, ".json"))
	}
	sort.Strings(codes)
	if len(codes) == 0 {
		return []string{"global"}
	}
	return codes
}
