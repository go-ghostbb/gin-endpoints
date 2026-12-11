<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# Gin Endpoints Changelog

## [Unreleased]

### Added

- Resolve the real path of every gin route, including all `Group()` prefixes, across functions and packages:
  parameters, return values, struct fields, interface methods and closures
- Gin Routes tool window
- Inline route hints at the end of each registration line; click to copy the path, URL or a cURL command
- Search Everywhere tab: search by path or method, or paste a real URL
- *Gin* framework in the built-in Endpoints tool window, and gin route resolution in URL search and the HTTP Client
- Interface calls are matched to implementations by type, not by method name
- Analysis statistics in idea.log and in the tool window status tooltip
- Integration and performance tests
