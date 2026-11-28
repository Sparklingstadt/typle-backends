package web

import (
	"bytes"
	"encoding/json"
	"errors"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"unicode/utf16"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
)

// The body of an /api/auth POST, read as better-call reads it for Better Auth's router (getBody of better-call/dist/
// utils.mjs, with allowedMediaTypes ["application/json"] as router in better-auth/dist/api/index.mjs sets it; no
// endpoint typle-r serves allows another), and then looked at by originCheckMiddleware
// (better-auth/dist/api/middlewares/origin-check.mjs), which the router runs on every request before the endpoint.
// Better Auth's order for a POST is: the body, originCheckMiddleware, the plugins' before hooks, the endpoint's body
// schema, its own middleware (formCsrfMiddleware), the endpoint.

// authBodyLimit bounds what is read of a body: far more than any login sends. A longer body is answered as a body that
// cannot be read.
const authBodyLimit = 1 << 20

var errAuthBodyTooLarge = errors.New("auth: request body is too large")

// authBody is a request's body as JSON.parse gives it. defined is false when there was none (undefined); value is then
// nil, as it is for JSON null. fields are the members of an object, as they were written.
type authBody struct {
	defined bool
	value   any
	fields  map[string]json.RawMessage
}

// object is the body's members when it is a JSON object, nil for any other body.
func (b authBody) object() map[string]any {
	m, _ := b.value.(map[string]any)
	return m
}

// apiError is the body of an APIError, { message, code } as JSON.stringify writes it; code is left out when "".
func apiError(message, code string) string {
	quoted, _ := marshalJS(message)
	if code == "" {
		return `{"message":` + quoted + `}`
	}
	return `{"message":` + quoted + `,"code":"` + code + `"}`
}

// marshalJS is JSON as JSON.stringify writes it: & < > as they are.
func marshalJS(v any) (string, error) {
	var b bytes.Buffer
	encoder := json.NewEncoder(&b)
	encoder.SetEscapeHTML(false)
	if err := encoder.Encode(v); err != nil {
		return "", err
	}
	return strings.TrimSuffix(b.String(), "\n"), nil
}

// readAuthBody is getBody: a Content-Type other than application/json (its media type, in any case) is 415, and so is
// a body without one unless it is empty (then the body is undefined); JSON that does not parse is 400. A body that
// cannot be read is no APIError: 500 without a body. It answers the request unless it returns true.
func (s *server) readAuthBody(w http.ResponseWriter, r *http.Request) (authBody, bool) {
	var data []byte
	var err error
	if r.Body != nil {
		data, err = readLimited(r.Body, authBodyLimit)
	}
	if err != nil {
		if errors.Is(err, errTooLarge) {
			err = errAuthBodyTooLarge
		}
		s.report(r, err, "auth.body")
		w.WriteHeader(http.StatusInternalServerError)
		return authBody{}, false
	}
	contentType := header(r, "Content-Type")
	normalized := strings.ToLower(contentType)
	mediaType, _, _ := strings.Cut(normalized, ";")
	if strings.TrimSpace(mediaType) != "application/json" {
		if normalized == "" {
			if len(data) == 0 {
				return authBody{}, true
			}
			(&authAnswer{}).write(w, http.StatusUnsupportedMediaType,
				apiError("Content-Type is required. Allowed types: application/json", "UNSUPPORTED_MEDIA_TYPE"))
			return authBody{}, false
		}
		(&authAnswer{}).write(w, http.StatusUnsupportedMediaType,
			apiError(`Content-Type "`+contentType+`" is not allowed. Allowed types: application/json`, "UNSUPPORTED_MEDIA_TYPE"))
		return authBody{}, false
	}
	// request.json() decodes the bytes as UTF-8, which drops a leading byte order mark, before JSON.parse.
	data = bytes.TrimPrefix(data, []byte("\xef\xbb\xbf"))
	body, ok := parseJSBody(data)
	if !ok {
		(&authAnswer{}).write(w, http.StatusBadRequest, apiError("Invalid JSON in request body", "BAD_REQUEST"))
		return authBody{}, false
	}
	return body, true
}

// parseJSBody is JSON.parse of data. Numbers are kept as written (json.Number), so that one past float64's range
// parses as it does in JavaScript (Infinity).
func parseJSBody(data []byte) (authBody, bool) {
	if !json.Valid(data) {
		return authBody{}, false
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	var value any
	if err := decoder.Decode(&value); err != nil {
		return authBody{}, false
	}
	body := authBody{defined: true, value: value}
	if _, isObject := value.(map[string]any); isObject {
		_ = json.Unmarshal(data, &body.fields)
	}
	return body, true
}

// authPost reads the body of an /api/auth POST and runs originCheckMiddleware on it, as Better Auth's router does
// before any endpoint. It answers the request unless it returns true.
func (s *server) authPost(w http.ResponseWriter, r *http.Request) (authBody, bool) {
	body, ok := s.readAuthBody(w, r)
	if !ok {
		return authBody{}, false
	}
	if !s.validateOrigin(w, r) || !s.checkRedirects(w, r, body) {
		return authBody{}, false
	}
	return body, true
}

// The redirects originCheckMiddleware checks, with the label of its error and its code (BASE_ERROR_CODES).
var redirectChecks = []struct{ field, label, code string }{
	{"callbackURL", "callbackURL", "INVALID_CALLBACK_URL"},
	{"redirectTo", "redirectURL", "INVALID_REDIRECT_URL"},
	{"errorCallbackURL", "errorCallbackURL", "INVALID_ERROR_CALLBACK_URL"},
	{"newUserCallbackURL", "newUserCallbackURL", "INVALID_NEW_USER_CALLBACK_URL"},
}

// checkRedirects is the rest of originCheckMiddleware: body.callbackURL (or, when that is falsy, the query's
// callbackURL), body.redirectTo, body.errorCallbackURL and body.newUserCallbackURL, each when truthy, must be a string
// (400 otherwise) that isTrustedOrigin accepts with allowRelativePaths (403 with its code otherwise), checked in that
// order. It answers the request unless it returns true.
func (s *server) checkRedirects(w http.ResponseWriter, r *http.Request, body authBody) bool {
	fields := body.object()
	for _, check := range redirectChecks {
		value := fields[check.field]
		if check.field == "callbackURL" && !jsTruthy(value) {
			value = queryValue(r, "callbackURL")
		}
		if !jsTruthy(value) {
			continue
		}
		text, isString := value.(string)
		if !isString {
			(&authAnswer{}).write(w, http.StatusBadRequest, apiError("Invalid "+check.label+": expected a string", ""))
			return false
		}
		if !s.trustedRedirect(text) {
			(&authAnswer{}).write(w, http.StatusForbidden, apiError("Invalid "+check.label, check.code))
			return false
		}
	}
	return true
}

// jsTruthy is JavaScript's truthiness of a JSON value (or of nil for undefined).
func jsTruthy(v any) bool {
	switch v := v.(type) {
	case nil:
		return false
	case bool:
		return v
	case string:
		return v != ""
	case json.Number:
		f, err := strconv.ParseFloat(string(v), 64)
		return err != nil || f != 0 // A number out of float64's range is ±Infinity, which is truthy.
	}
	return true
}

// queryValue is better-call's query[name]: undefined (nil) when absent, the string when given once, and an array of
// them when repeated, read as URLSearchParams reads the query.
func queryValue(r *http.Request, name string) any {
	var values []any
	if r.URL.RawQuery != "" {
		for _, pair := range strings.Split(r.URL.RawQuery, "&") {
			if pair == "" {
				continue
			}
			key, value, _ := strings.Cut(pair, "=")
			if auth.DecodeFormComponent(key) == name {
				values = append(values, auth.DecodeFormComponent(value))
			}
		}
	}
	switch len(values) {
	case 0:
		return nil
	case 1:
		return values[0]
	}
	return values
}

// trustedRedirect is isTrustedOrigin(url, { allowRelativePaths: true }) with typle-r's trusted origins (AUTH_URL's
// origin): matchesOriginPattern of better-auth/dist/auth/trusted-origins.mjs. A text starting with / must be a safe
// path of this site (isSafeRelativeURL); any other must be a URL at AUTH_URL's origin.
func (s *server) trustedRedirect(raw string) bool {
	if strings.HasPrefix(raw, "/") {
		return safeRelativeURL(raw)
	}
	origin := whatwgOrigin(raw)
	return origin != "" && origin == normalizedOrigin(s.config.BaseURL.String())
}

// isControl is CONTROL_CHARACTER_PATTERN: U+0000 to U+001F and U+007F to U+009F.
func isControl(c rune) bool { return c <= 0x1f || c >= 0x7f && c <= 0x9f }

// safeRelativeURL is isSafeRelativeURL: a path from the root that no browser or router could read as another host (not
// //, no backslash, no control character, no encoded / or \ before the query). Such a path always resolves to the
// same origin, which is the rest of its check.
func safeRelativeURL(value string) bool {
	if !strings.HasPrefix(value, "/") || strings.HasPrefix(value, "//") || strings.Contains(value, `\`) || strings.ContainsFunc(value, isControl) {
		return false
	}
	path := value
	if end := strings.IndexAny(value, "?#"); end >= 0 {
		path = value[:end]
	}
	lower := strings.ToLower(path)
	return !strings.Contains(lower, "%2f") && !strings.Contains(lower, "%5c")
}

// whatwgOrigin is new URL(raw).origin for an http or https URL, read as the URL standard reads it before
// normalizedOrigin: without the leading and trailing spaces and control characters, without tabs and newlines, with \
// as /, and with any slashes after the scheme (or none) taken as the two before the host. "" for any other text.
func whatwgOrigin(raw string) string {
	raw = strings.TrimFunc(raw, func(c rune) bool { return c <= 0x20 })
	raw = strings.NewReplacer("\t", "", "\n", "", "\r", "").Replace(raw)
	colon := strings.IndexByte(raw, ':')
	if colon < 0 {
		return ""
	}
	scheme := strings.ToLower(raw[:colon])
	if scheme != "http" && scheme != "https" {
		return ""
	}
	rest := strings.ReplaceAll(raw[colon+1:], `\`, "/")
	return normalizedOrigin(scheme + "://" + strings.TrimLeft(rest, "/"))
}

// jsType is the type zod names for a JSON value: undefined (nil with defined false), null, boolean, number, string,
// array or object.
func jsType(v any, defined bool) string {
	switch v.(type) {
	case nil:
		if !defined {
			return "undefined"
		}
		return "null"
	case bool:
		return "boolean"
	case json.Number:
		return "number"
	case string:
		return "string"
	case []any:
		return "array"
	}
	return "object"
}

// validation collects the issues of a body schema, as better-call's runValidation joins them: "[body.<path>]
// <message>", separated by "; ".
type validation []string

func (v *validation) add(path, message string) {
	at := "body"
	if path != "" {
		at += "." + path
	}
	*v = append(*v, "["+at+"] "+message)
}

// expect checks an optional field against z.string() or z.boolean() (want "string" or "boolean"): absent is fine.
func (v *validation) expect(fields map[string]any, name, want string) {
	value, present := fields[name]
	if !present {
		return
	}
	if got := jsType(value, true); got != want {
		v.add(name, "Invalid input: expected "+want+", received "+got)
	}
}

// answer writes better-call's 400 for a body its schema refuses, and reports whether it did.
func (v validation) answer(w http.ResponseWriter) bool {
	if len(v) == 0 {
		return false
	}
	(&authAnswer{}).write(w, http.StatusBadRequest, apiError(strings.Join(v, "; "), "VALIDATION_ERROR"))
	return true
}

// expectObject checks the body against z.object(...): undefined is fine only when the object is optional.
func (v *validation) expectObject(body authBody, optional bool) bool {
	if !body.defined && optional {
		return true
	}
	if got := jsType(body.value, body.defined); got != "object" {
		v.add("", "Invalid input: expected object, received "+got)
		return false
	}
	return true
}

// validateSignOutBody is signOutBodySchema of better-auth/dist/api/routes/sign-out.mjs: an optional object whose
// callbackURL and state are strings and disableRedirect a boolean. It answers the request when the body fails it.
func validateSignOutBody(w http.ResponseWriter, body authBody) bool {
	var issues validation
	if issues.expectObject(body, true) && body.defined {
		fields := body.object()
		issues.expect(fields, "callbackURL", "string")
		issues.expect(fields, "disableRedirect", "boolean")
		issues.expect(fields, "state", "string")
	}
	return !issues.answer(w)
}

// jsEntries are the members of a JSON object in the order a JavaScript object has them: the keys that are array
// indices first, in ascending order, then the others as written; a repeated key keeps its first place and its last
// value. ok is false when raw is no object.
func jsEntries(raw json.RawMessage) (entries []auth.Param, ok bool) {
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	if t, err := decoder.Token(); err != nil || t != json.Delim('{') {
		return nil, false
	}
	at := map[string]int{}
	for decoder.More() {
		t, err := decoder.Token()
		if err != nil {
			return nil, false
		}
		key, _ := t.(string)
		var value json.RawMessage
		if err := decoder.Decode(&value); err != nil {
			return nil, false
		}
		if i, seen := at[key]; seen {
			entries[i].Value = string(value)
			continue
		}
		at[key] = len(entries)
		entries = append(entries, auth.Param{Name: key, Value: string(value)})
	}
	sort.SliceStable(entries, func(i, j int) bool {
		a, aIndex := arrayIndex(entries[i].Name)
		b, bIndex := arrayIndex(entries[j].Name)
		if aIndex && bIndex {
			return a < b
		}
		return aIndex && !bIndex
	})
	return entries, true
}

// arrayIndex reports whether key is an array index (a canonical number from 0 to 2^32 - 2) and which.
func arrayIndex(key string) (uint64, bool) {
	if key == "" || len(key) > 1 && key[0] == '0' {
		return 0, false
	}
	n, err := strconv.ParseUint(key, 10, 64)
	return n, err == nil && n < 1<<32-1
}

// jsSpread is the members {...value} gives of a JSON value: an object's (jsEntries), an array's elements under their
// indices, a string's UTF-16 code units under theirs, and nothing of anything else.
func jsSpread(raw json.RawMessage) []auth.Param {
	if entries, ok := jsEntries(raw); ok {
		return entries
	}
	var value any
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	if decoder.Decode(&value) != nil {
		return nil
	}
	var spread []auth.Param
	switch value := value.(type) {
	case []any:
		var elements []json.RawMessage
		_ = json.Unmarshal(raw, &elements)
		for i, element := range elements {
			spread = append(spread, auth.Param{Name: strconv.Itoa(i), Value: string(element)})
		}
	case string:
		for i, unit := range utf16.Encode([]rune(value)) {
			encoded, _ := marshalJS(string(utf16.Decode([]uint16{unit})))
			spread = append(spread, auth.Param{Name: strconv.Itoa(i), Value: encoded})
		}
	}
	return spread
}
