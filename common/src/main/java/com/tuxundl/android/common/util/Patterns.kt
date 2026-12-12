package com.tuxundl.android.common.util

/**
 * A single file name (not a path). Rejects "." and ".." (directory
 * traversal when a caller joins the name onto a directory), path
 * separators, leading/trailing whitespace and control characters.
 * Names with inner spaces or non-ASCII letters (e.g. Chinese) and
 * dotfiles like ".hidden" stay valid.
 */
val PatternFileName = Regex("""(?!\.{1,2}$)(?!\s)(?!.*\s$)[^\\/*&%\p{Cc}]+""")
