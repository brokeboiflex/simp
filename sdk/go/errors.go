package simp

import "errors"

// HttpError represents an HTTP protocol error with an explicit status code and message.
type HttpError struct {
	Status  int
	Message string
	Body    map[string]any
}

func (e *HttpError) Error() string {
	return e.Message
}

// NewHttpError creates an HttpError with the standard {success: false, error: message} envelope.
func NewHttpError(status int, message string, extra ...map[string]any) *HttpError {
	body := map[string]any{
		"success": false,
		"error":   message,
	}
	for _, m := range extra {
		for k, v := range m {
			body[k] = v
		}
	}
	return &HttpError{
		Status:  status,
		Message: message,
		Body:    body,
	}
}

func BadRequest(message string, extra ...map[string]any) *HttpError {
	return NewHttpError(400, message, extra...)
}

func Unauthorized(message string) *HttpError {
	if message == "" {
		message = "Unauthorized"
	}
	return NewHttpError(401, message)
}

func Forbidden(message string) *HttpError {
	if message == "" {
		message = "Forbidden"
	}
	return NewHttpError(403, message)
}

func NotFound(message string) *HttpError {
	if message == "" {
		message = "Not Found"
	}
	return NewHttpError(404, message)
}

func Conflict(message string) *HttpError {
	return NewHttpError(409, message)
}

func Gone(message string) *HttpError {
	return NewHttpError(410, message)
}

func PayloadTooLarge(message string) *HttpError {
	return NewHttpError(413, message)
}

func TooManyRequests(message string) *HttpError {
	return NewHttpError(429, message)
}

// IndeterminateDispatchError indicates that command queueing encountered an
// uncertain storage failure and locked commit verification also failed, leaving
// the actual command commit status unknown.
type IndeterminateDispatchError struct {
	Cause error
}

func (e *IndeterminateDispatchError) Error() string {
	if e != nil && e.Cause != nil {
		return "Indeterminate SMS command dispatch: " + e.Cause.Error()
	}
	return "Indeterminate SMS command dispatch"
}

func (e *IndeterminateDispatchError) Unwrap() error {
	if e == nil {
		return nil
	}
	return e.Cause
}

// ToErrorResponse converts any error into an HTTP status code and JSON body map.
func ToErrorResponse(err error) (int, map[string]any) {
	var httpErr *HttpError
	if errors.As(err, &httpErr) {
		if httpErr.Body != nil {
			return httpErr.Status, httpErr.Body
		}
		return httpErr.Status, map[string]any{
			"success": false,
			"error":   httpErr.Message,
		}
	}
	return 500, map[string]any{
		"success": false,
		"error":   "Internal server error",
	}
}
