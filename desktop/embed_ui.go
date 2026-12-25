package main

import (
	"embed"
	"io/fs"
)

//go:embed ui_dist/*
var embeddedUIFS embed.FS

func uiSubFS() fs.FS {
	sub, err := fs.Sub(embeddedUIFS, "ui_dist")
	if err != nil {
		panic(err)
	}
	return sub
}
