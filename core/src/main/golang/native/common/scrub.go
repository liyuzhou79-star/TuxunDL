package common

import (
	"net/url"
	"regexp"
	"strings"
)

// urlPattern matches scheme://... up to whitespace or a quote/bracket,
// mirroring the Kotlin scrubUrl rule (service util/UrlScrubber.kt).
var urlPattern = regexp.MustCompile(`[a-zA-Z][a-zA-Z0-9+.-]*://[^\s"'<>]*`)

// ScrubURLs redacts URLs in a message before it reaches the core log
// or any user-visible surface (#25). http/https URLs keep only
// scheme://host/… — path, query, fragment and userinfo (where
// subscription/provider tokens live) never appear. Other schemes
// show the scheme alone; an unparseable match shows scheme://… and
// never falls back to the original text.
func ScrubURLs(message string) string {
	if !strings.Contains(message, "://") {
		return message
	}

	return urlPattern.ReplaceAllStringFunc(message, func(match string) string {
		parsed, err := url.Parse(match)
		if err != nil || parsed.Scheme == "" {
			if scheme, _, found := strings.Cut(match, "://"); found && scheme != "" {
				return scheme + "://…"
			}

			return "url hidden"
		}

		if (parsed.Scheme == "http" || parsed.Scheme == "https") && parsed.Host != "" {
			return parsed.Scheme + "://" + parsed.Host + "/…"
		}

		return parsed.Scheme + "://…"
	})
}
