// SPDX-License-Identifier: Apache-2.0
// One JSON request on stdin. The compiler sees one in-memory source file, a
// fixed configuration and the upstream embedded standard library. No CLI flags.
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"io/fs"
	"os"
	"path"
	"regexp"
	"runtime"
	"runtime/debug"
	"sort"
	"strings"
	"testing/fstest"
	"unicode/utf8"

	"github.com/microsoft/typescript-go/internal/ast"
	"github.com/microsoft/typescript-go/internal/astnav"
	"github.com/microsoft/typescript-go/internal/bundled"
	"github.com/microsoft/typescript-go/internal/checker"
	"github.com/microsoft/typescript-go/internal/compiler"
	"github.com/microsoft/typescript-go/internal/core"
	"github.com/microsoft/typescript-go/internal/scanner"
	"github.com/microsoft/typescript-go/internal/tsoptions"
	"github.com/microsoft/typescript-go/internal/vfs/iovfs"
)

const (
	maxSource   = 512 << 10
	maxRequest  = 7 << 20
	maxFindings = 64
)

var identifier = regexp.MustCompile(`^[a-zA-Z_$][a-zA-Z0-9_$]{0,95}$`)

type finding struct {
	Available []string `json:"available,omitempty"`
	Code      int32    `json:"code"`
	Line      int      `json:"line"`
	Column    int      `json:"column"`
	Member    string   `json:"member,omitempty"`
}
type result struct {
	OK     bool      `json:"ok"`
	Errors []finding `json:"errors"`
}

func readInput(r io.Reader) (map[string]string, bool) {
	b, err := io.ReadAll(io.LimitReader(r, maxRequest+1))
	if err != nil || len(b) > maxRequest || !utf8.Valid(b) {
		return nil, false
	}
	d := json.NewDecoder(bytes.NewReader(b))
	if tok, err := d.Token(); err != nil || tok != json.Delim('{') {
		return nil, false
	}
	data := map[string]string{}
	for d.More() {
		k, err := d.Token()
		if err != nil || (k != "path" && k != "before" && k != "after") {
			return nil, false
		}
		key := k.(string)
		if _, exists := data[key]; exists {
			return nil, false
		}
		val, err := d.Token()
		text, ok := val.(string)
		if !ok || err != nil || len(text) > maxSource {
			return nil, false
		}
		data[key] = text
	}
	if tok, err := d.Token(); err != nil || tok != json.Delim('}') || len(data) != 3 {
		return nil, false
	}
	if _, err := d.Token(); err != io.EOF {
		return nil, false
	}
	p := data["path"]
	if !fs.ValidPath(p) || len(p) > 512 || strings.ContainsAny(p, ":\\\x00\r\n") || (path.Ext(p) != ".ts" && path.Ext(p) != ".tsx") {
		return nil, false
	}
	return data, true
}

type identity struct {
	code              int32
	symbol, arguments string
}

// Prefer bindings used on the same receiver nearby, then offer both operations
// and state. Identifiers with the same spelling in nested scopes are not evidence.
func memberHints(c *checker.Checker, source *ast.SourceFile, pos int) []string {
	token := astnav.GetTokenAtPosition(source, pos)
	if token == nil || token.Parent == nil || !ast.IsPropertyAccessExpression(token.Parent) || token.Parent.Name() != token {
		return nil
	}
	access := token.Parent
	receiver := access.AsPropertyAccessExpression().Expression
	typ := c.GetTypeAtLocation(receiver)
	if access.AsPropertyAccessExpression().QuestionDotToken != nil {
		typ = c.GetNonNullableType(typ)
	}

	proximity := make(map[string]int)
	if ast.IsIdentifier(receiver) {
		if binding := c.GetSymbolAtLocation(receiver); binding != nil {
			var scan func(*ast.Node) bool
			scan = func(n *ast.Node) bool {
				if n.End() < pos-4096 || n.Pos() > pos+4096 {
					return false
				}
				if n != access && ast.IsPropertyAccessExpression(n) {
					other := n.AsPropertyAccessExpression().Expression
					if ast.IsIdentifier(other) && c.GetSymbolAtLocation(other) == binding {
						name := n.Name().Text()
						dist := n.Name().Pos() - pos
						if dist < 0 {
							dist = -dist
						}
						if prev, ok := proximity[name]; !ok || dist < prev {
							proximity[name] = dist
						}
					}
				}
				return n.ForEachChild(scan)
			}
			source.ForEachChild(scan)
		}
	}
	var near, methods, fields []string
	for _, prop := range c.GetPropertiesOfType(typ) {
		if len(prop.Name) > 48 || !identifier.MatchString(prop.Name) || strings.HasPrefix(prop.Name, "__") {
			continue
		}
		local := false
		for _, decl := range prop.Declarations {
			if ast.GetSourceFileOfNode(decl) == source {
				local = true
				break
			}
		}
		if !local || !c.IsValidPropertyAccessForCompletions(access, typ, prop) {
			continue
		}
		if _, seen := proximity[prop.Name]; seen {
			near = append(near, prop.Name)
		} else if len(c.GetSignaturesOfType(c.GetNonNullableType(c.GetTypeOfSymbolAtLocation(prop, access)), checker.SignatureKindCall)) > 0 {
			if len(methods) < 12 {
				methods = append(methods, prop.Name)
			}
		} else if len(fields) < 12 {
			fields = append(fields, prop.Name)
		}
		if len(near) == len(proximity) && len(methods) >= 12 && len(fields) >= 12 {
			break
		}
	}
	sort.SliceStable(near, func(i, j int) bool { return proximity[near[i]] < proximity[near[j]] })
	var names []string
	for i := 0; len(names) < 12 && (i < len(near) || i < len(methods) || i < len(fields)); i++ {
		for _, group := range [][]string{near, methods, fields} {
			if i < len(group) && len(names) < 12 {
				names = append(names, group[i])
			}
		}
	}
	return names
}

// Match diagnostics independent of offsets. One old finding can cancel at most one new finding.
func inspect(filename, text string, visit func(identity, finding, func() []string)) bool {
	// Do not give the user-supplied path to the compiler. Source directives
	// cannot reach files outside this read-only map, even with absolute paths.
	cfg := `{"compilerOptions":{"noResolve":true,"types":[],"noEmit":true,"skipLibCheck":true,"strict":true,"module":"esnext","jsx":"preserve","target":"es2022","lib":["es2022"]},"files":["` + filename + `"]}`
	files := fstest.MapFS{
		filename:        &fstest.MapFile{Data: []byte(text)},
		"tsconfig.json": &fstest.MapFile{Data: []byte(cfg)},
	}
	host := compiler.NewCompilerHost("/", bundled.WrapFS(iovfs.From(files, true)), bundled.LibPath(), nil, nil, nil)
	config, errs := tsoptions.GetParsedCommandLineOfConfigFile("/tsconfig.json", &core.CompilerOptions{}, nil, host, nil)
	if len(errs) > 0 || config == nil || !config.CompilerOptions().NoResolve.IsTrue() {
		return false
	}
	prog := compiler.NewProgram(compiler.ProgramOptions{Config: config, Host: host, SingleThreaded: core.TSTrue})
	source := prog.GetSourceFile("/" + filename)
	ctx := context.Background()
	if source == nil || len(prog.GetSyntacticDiagnostics(ctx, source)) != 0 {
		return false
	}
	diagnostics := prog.GetSemanticDiagnostics(ctx, source)
	checker, release := prog.GetTypeCheckerForFile(ctx, source)
	defer release()
	for _, d := range diagnostics {
		if d.File() != source || (d.Code() != 2304 && d.Code() != 2339 && d.Code() != 2551) {
			continue
		}
		line, col := scanner.GetECMALineAndUTF16CharacterOfPosition(source, d.Pos())
		f := finding{Code: d.Code(), Line: line + 1, Column: int(col) + 1}
		name := source.Text()[d.Pos():d.End()]
		if identifier.MatchString(name) {
			f.Member = name
		}
		args, _ := json.Marshal(d.MessageArgs())
		visit(identity{d.Code(), name, string(args)}, f, func() []string { return memberHints(checker, source, d.Pos()) })
	}
	return true
}

func check(r io.Reader) (answer result) {
	bad := result{Errors: []finding{}}
	defer func() {
		if recover() != nil {
			answer = bad
		}
	}()
	fields, ok := readInput(r)
	if !ok || !bundled.Embedded {
		return bad
	}
	file := "input" + path.Ext(fields["path"])
	counts := map[identity]int{}
	if !inspect(file, fields["before"], func(k identity, _ finding, _ func() []string) { counts[k]++ }) {
		return bad
	}
	out := result{OK: true, Errors: []finding{}}
	if !inspect(file, fields["after"], func(k identity, f finding, hints func() []string) {
		if counts[k] > 0 {
			counts[k]--
			return
		}
		if len(out.Errors) < maxFindings {
			// Bound the response. Only the first new error feeds the repair prompt.
			if len(out.Errors) == 0 && f.Code != 2304 {
				f.Available = hints()
			}
			out.Errors = append(out.Errors, f)
		} else {
			out.OK = false
		}
	}) || !out.OK {
		return bad
	}
	return out
}

func main() {
	debug.SetTraceback("none")
	debug.SetMemoryLimit(192 << 20)
	runtime.GOMAXPROCS(2)
	_ = json.NewEncoder(os.Stdout).Encode(check(os.Stdin))
}
