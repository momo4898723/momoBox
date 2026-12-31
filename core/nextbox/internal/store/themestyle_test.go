package store

import (
	"os"
	"path/filepath"
	"testing"
)

// A new installation starts with the two-colour theme; one that already has
// settings keeps what it had, also when its file never named the style.
func TestThemeStyleOfNewAndOldInstallations(t *testing.T) {
	fresh, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	if got := fresh.Settings().ThemeStyle; got != "duo" {
		t.Errorf("new installation: style %q, want duo", got)
	}
	dir := t.TempDir()
	os.WriteFile(filepath.Join(dir, "settings.json"), []byte(`{"theme":"dark","accentColor":"#1370F3"}`), 0o644)
	old, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if got := old.Settings().ThemeStyle; got != "" {
		t.Errorf("existing installation: style %q, want one colour", got)
	}
}

// momoBox defaults: dark theme, warm gold primary, silver-white secondary,
// and no pink legacy default anywhere in a fresh install.
func TestMomoBoxThemeDefaults(t *testing.T) {
	d := DefaultSettings()
	if d.Theme != "dark" || d.AccentColor != "#D4A24E" || d.AccentColor2 != "#C0C8D4" {
		t.Errorf("defaults: theme=%q accent=%q accent2=%q", d.Theme, d.AccentColor, d.AccentColor2)
	}
	fresh, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	s := fresh.Settings()
	if s.Theme != "dark" || s.AccentColor != "#D4A24E" || s.AccentColor2 != "#C0C8D4" || s.ThemeStyle != "duo" {
		t.Errorf("fresh install: %+v", s)
	}
	// An existing user colour survives fillDefaults untouched.
	old := Settings{Theme: "light", AccentColor: "#1370F3"}
	old.fillDefaults()
	if old.Theme != "light" || old.AccentColor != "#1370F3" {
		t.Errorf("existing settings overwritten: %+v", old)
	}
}
