//go:build cgo

package main

import (
	"context"
	"encoding/json"

	"github.com/v7lthronyx1/filternet/bridge"
	"github.com/v7lthronyx1/filternet/pkg/filternet"
)

const (
	filternetScanMethod       Method = "filternetScan"
	filternetCancelMethod     Method = "filternetCancel"
	filternetRenderHtmlMethod Method = "filternetRenderHtml"
	filternetRegionsMethod    Method = "filternetRegions"
	filternetProgressMessage  MessageType = "filternetProgress"
)

var filterNetManager = bridge.NewManager()

func protectFilterNetSocket(fd uintptr) error {
	tunLock.Lock()
	th := tunHandler
	if th == nil || !th.limit.TryAcquire(1) {
		tunLock.Unlock()
		return nil
	}
	tunLock.Unlock()
	defer th.limit.Release(1)
	if th.listener != nil {
		protect(th.callback, int(fd))
	}
	return nil
}

func handleFilterNetAction(action *Action, result ActionResult) bool {
	switch action.Method {
	case filternetRegionsMethod:
		data, err := json.Marshal(bridge.Regions())
		if err != nil {
			result.error(err.Error())
			return true
		}
		result.success(string(data))
		return true
	case filternetCancelMethod:
		scanID, _ := action.Data.(string)
		result.success(filterNetManager.Cancel(scanID))
		return true
	case filternetRenderHtmlMethod:
		raw, _ := action.Data.(string)
		var req bridge.RenderHTMLRequest
		if err := json.Unmarshal([]byte(raw), &req); err != nil {
			result.error(err.Error())
			return true
		}
		path, err := bridge.RenderHTML(req)
		if err != nil {
			result.error(err.Error())
			return true
		}
		result.success(path)
		return true
	case filternetScanMethod:
		raw, _ := action.Data.(string)
		var req bridge.ScanRequest
		if err := json.Unmarshal([]byte(raw), &req); err != nil {
			result.error(err.Error())
			return true
		}
		env, err := filterNetManager.RunScan(
			context.Background(),
			req,
			protectFilterNetSocket,
			nil,
			func(scanID string, p filternet.Progress) {
				sendMessage(Message{
					Type: filternetProgressMessage,
					Data: map[string]interface{}{
						"scanId":  scanID,
						"stage":   p.Stage,
						"percent": p.Percent,
						"detail":  p.Detail,
					},
				})
			},
		)
		if env != nil && env.Report != nil {
			encoded, mErr := json.Marshal(env)
			if mErr != nil {
				result.error(mErr.Error())
				return true
			}
			result.success(string(encoded))
			return true
		}
		if err != nil {
			result.error(err.Error())
			return true
		}
		encoded, mErr := json.Marshal(env)
		if mErr != nil {
			result.error(mErr.Error())
			return true
		}
		result.success(string(encoded))
		return true
	default:
		return false
	}
}
