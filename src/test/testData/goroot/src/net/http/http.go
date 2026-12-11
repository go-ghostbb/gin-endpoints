// 測試用的 net/http 假套件：只有分析會用到的常數與型別。
package http

const (
	MethodGet     = "GET"
	MethodHead    = "HEAD"
	MethodPost    = "POST"
	MethodPut     = "PUT"
	MethodPatch   = "PATCH"
	MethodDelete  = "DELETE"
	MethodOptions = "OPTIONS"
)

const StatusOK = 200

type FileSystem interface{}
