// SPDX-License-Identifier: Apache-2.0
// One JSON request on stdin. The compiler sees one in-memory source file, a
// fixed configuration and the upstream embedded standard library. No CLI flags.
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"html"
	"io"
	"io/fs"
	"os"
	"path"
	"regexp"
	"runtime"
	"runtime/debug"
	"sort"
	"strconv"
	"strings"
	"testing/fstest"
	"unicode/utf16"
	"unicode/utf8"

	"github.com/microsoft/typescript-go/internal/ast"
	"github.com/microsoft/typescript-go/internal/astnav"
	"github.com/microsoft/typescript-go/internal/bundled"
	"github.com/microsoft/typescript-go/internal/checker"
	"github.com/microsoft/typescript-go/internal/compiler"
	"github.com/microsoft/typescript-go/internal/core"
	"github.com/microsoft/typescript-go/internal/parser"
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

type readBinding struct {
	Line    int      `json:"line"`
	Name    string   `json:"name"`
	Members []string `json:"members"`
}

type finding struct {
	ReadBindings []readBinding `json:"readBindings,omitempty"`
	Callback     []int         `json:"callback,omitempty"`
	UsageLines   []int         `json:"usageLines,omitempty"`
	Available    []string      `json:"available,omitempty"`
	Code         int32         `json:"code"`
	Line         int           `json:"line"`
	Column       int           `json:"column"`
	Member       string        `json:"member,omitempty"`
}
type result struct {
	Targets          *[]target `json:"targets,omitempty"`
	EffectCalls      []string  `json:"effectCalls,omitempty"`
	ProbeReady       bool      `json:"probeReady,omitempty"`
	CallbackVerified bool      `json:"callbackVerified,omitempty"`
	OK               bool      `json:"ok"`
	Errors           []finding `json:"errors"`
}

var controlID = regexp.MustCompile(`^[A-Za-z][A-Za-z_-]{2,47}$`)
var controlEvent = regexp.MustCompile(`^on[A-Z][A-Za-z0-9_]{0,45}$`)
var cueName = regexp.MustCompile(`^[a-zA-Z][a-zA-Z_-]{1,39}$`)
var writeProp = regexp.MustCompile(`^onChange([A-Z][A-Za-z]{0,23})?$`)

type controlBinding struct {
	Prop string `json:"prop"`
	Expr string `json:"expr"`
}

type target struct {
	ID       string           `json:"id"`
	Event    string           `json:"event"`
	Start    int              `json:"start"`
	End      int              `json:"end"`
	Cues     []string         `json:"cues,omitempty"`
	Bindings []controlBinding `json:"bindings,omitempty"`
}

func readInput(r io.Reader, ids map[string]bool) (map[string]string, bool) {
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
		if err == nil && k == "targets" {
			if tok, err := d.Token(); err != nil || tok != json.Delim('[') || len(ids) != 0 {
				return nil, false
			}
			for d.More() {
				token, err := d.Token()
				id, ok := token.(string)
				if err != nil || !ok || !controlID.MatchString(id) || ids[id] || len(ids) >= 12 {
					return nil, false
				}
				ids[id] = true
			}
			if tok, err := d.Token(); err != nil || tok != json.Delim(']') || len(ids) == 0 {
				return nil, false
			}
			continue
		}
		if err != nil || (k != "path" && k != "before" && k != "after" && k != "callbackSpan") {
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
	if tok, err := d.Token(); err != nil || tok != json.Delim('}') {
		return nil, false
	}
	if _, err := d.Token(); err != io.EOF {
		return nil, false
	}
	if _, ok := data["before"]; !ok {
		return nil, false
	}
	if _, ok := data["after"]; !ok {
		return nil, false
	}
	if v, ok := data["callbackSpan"]; ok && (len(v) > 13 || v == "") {
		return nil, false
	}
	p := data["path"]
	if len(ids) != 0 && (data["before"] != data["after"] || path.Ext(p) != ".tsx" || data["callbackSpan"] != "") {
		return nil, false
	}
	if !fs.ValidPath(p) || len(p) > 512 || strings.ContainsAny(p, ":\\\x00\r\n") || (path.Ext(p) != ".ts" && path.Ext(p) != ".tsx") {
		return nil, false
	}
	return data, true
}

type identity struct {
	code              int32
	symbol, arguments string
}

func hintName(s string) bool {
	return len(s) <= 48 && identifier.MatchString(s) && !strings.HasPrefix(s, "__")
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
		if !hintName(prop.Name) {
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

// Explicit writes, sequence expressions and suspended computations can hide
// inside an otherwise harmless-looking initializer, index or call argument.
// Plain calls remain eligible as effect examples, never as local reads.
func unsafeExample(n *ast.Node) bool {
	if ast.IsBinaryExpression(n) {
		op := n.AsBinaryExpression().OperatorToken.Kind
		return op == ast.KindCommaToken || ast.IsAssignmentOperator(op)
	}
	return ast.IsDeleteExpression(n) || ast.IsPostfixUnaryExpression(n) ||
		(ast.IsPrefixUnaryExpression(n) && ast.IsPostfixUnaryOperator(n.AsPrefixUnaryExpression().Operator)) ||
		ast.IsAwaitExpression(n) || ast.IsYieldExpression(n)
}

func invokedMember(n *ast.Node) bool {
	for ast.IsOuterExpression(n.Parent, ast.OEKAll) && n.Parent.Expression() == n {
		n = n.Parent
	}
	return (ast.IsCallOrNewExpression(n.Parent) && n.Parent.Expression() == n) ||
		(ast.IsTaggedTemplateExpression(n.Parent) && n.Parent.AsTaggedTemplateExpression().Tag == n)
}

// A selected local read can reveal its result shape through other uses even
// when an imported receiver has type any. Return names only, never source.
func localRead(c *checker.Checker, source *ast.SourceFile, stmt *ast.Node, line, lo, hi int) *readBinding {
	if !ast.IsVariableStatement(stmt) || !ast.IsBlock(stmt.Parent) {
		return nil
	}
	decls := stmt.AsVariableStatement().DeclarationList.AsVariableDeclarationList().Declarations.Nodes
	if len(decls) != 1 || !ast.IsVarConst(decls[0]) || !ast.IsIdentifier(decls[0].Name()) {
		return nil
	}
	decl := decls[0]
	var invokes ast.Visitor
	invokes = func(n *ast.Node) bool {
		return unsafeExample(n) || ast.IsCallLikeExpression(n) || n.ForEachChild(invokes)
	}
	name := decl.Name().Text()
	init := decl.AsVariableDeclaration().Initializer
	if !hintName(name) || init == nil || invokes(init) {
		return nil
	}
	binding := c.GetSymbolAtLocation(decl.Name())
	if binding == nil || len(binding.Declarations) != 1 || binding.Declarations[0] != decl {
		return nil
	}
	read := &readBinding{Line: line, Name: name, Members: []string{}}
	seen := map[string]bool{}
	limit := stmt.End() + 4096
	var scan ast.Visitor
	scan = func(n *ast.Node) bool {
		if n.End() <= stmt.End() || n.Pos() >= limit || unsafeExample(n) || ast.IsFunctionLike(n) ||
			ast.IsClassLike(n) || ast.IsTypeNode(n) || ast.IsTemplateExpression(n) {
			return false
		}
		if n.End() <= limit && ast.IsPropertyAccessExpression(n) && ast.IsIdentifier(n.Name()) &&
			!ast.IsAssignmentTarget(n) && !invokedMember(n) {
			obj := n.AsPropertyAccessExpression().Expression
			if ast.IsIdentifier(obj) && obj.Text() == name && c.GetSymbolAtLocation(obj) == binding &&
				(n.End() <= lo || scanner.GetTokenPosOfNode(obj, source, false) > hi) {
				member := n.Name().Text()
				if hintName(member) && !seen[member] {
					seen[member] = true
					read.Members = append(read.Members, member)
					if len(read.Members) == 8 {
						return true
					}
				}
			}
		}
		return n.ForEachChild(scan)
	}
	stmt.Parent.ForEachChild(scan)
	return read
}

// Return navigation coordinates and bounded identifiers. A common unchanged prefix/suffix is
// intentionally conservative for multiple edits. Never suggest the edited
// handler as an example of how to implement itself.
func (f *finding) usageLines(c *checker.Checker, source *ast.SourceFile, pos int, before string) []int {
	token := astnav.GetTokenAtPosition(source, pos)
	if token == nil || token.Parent == nil || !ast.IsPropertyAccessExpression(token.Parent) || token.Parent.Name() != token {
		return nil
	}
	receiver := token.Parent.AsPropertyAccessExpression().Expression
	handler := ast.GetContainingFunction(token)
	if !ast.IsIdentifier(receiver) || handler == nil {
		return nil
	}
	binding := c.GetSymbolAtLocation(receiver)
	if binding == nil || len(binding.Declarations) != 1 {
		return nil
	}
	owner := ast.GetContainingFunction(binding.Declarations[0])
	if owner == nil || (handler != owner && ast.GetContainingFunction(handler) != owner) {
		return nil
	}
	text := source.Text()
	lo, hi := 0, len(text)
	for lo < len(before) && lo < hi && before[lo] == text[lo] {
		lo++
	}
	for j := len(before); j > lo && hi > lo && before[j-1] == text[hi-1]; j-- {
		hi--
	}
	if pos < lo || pos >= hi {
		return nil
	}
	// Discard the partial lines at both splice boundaries.
	lo = strings.LastIndexAny(text[:lo], "\r\n\u2028\u2029") + 1
	for hi < len(text) && text[hi] != '\n' && text[hi] != '\r' {
		hi++
	}
	start := func(n *ast.Node) int { return scanner.GetTokenPosOfNode(n, source, false) }
	calls := map[string]bool{}
	hidden := map[*ast.Symbol]bool{}
	// A newly declared local can mask an existing state holder in the
	// enclosing function. Resolve at the parent scope, not by spelling.
	var collect ast.Visitor
	collect = func(n *ast.Node) bool {
		if n.End() <= lo || n.Pos() >= hi || ast.IsFunctionLike(n) {
			return false
		}
		if ast.IsVariableDeclaration(n) && ast.IsIdentifier(n.Name()) && handler != owner && len(hidden) < 8 {
			outer := c.ResolveName(n.Name().Text(), handler.Parent, ast.SymbolFlagsValue, true)
			if outer != nil && len(outer.Declarations) == 1 && ast.GetContainingFunction(outer.Declarations[0]) == owner {
				hidden[outer] = true
			}
		}
		if ast.IsCallExpression(n) && len(calls) < 12 {
			expr := n.AsCallExpression().Expression
			if ast.IsPropertyAccessExpression(expr) {
				obj := expr.AsPropertyAccessExpression().Expression
				if ast.IsIdentifier(obj) && c.GetSymbolAtLocation(obj) == binding {
					calls[expr.Name().Text()] = true
				}
			}
		}
		return n.ForEachChild(collect)
	}
	handler.ForEachChild(collect)
	if len(hidden) == 0 && len(calls) == 0 {
		return nil
	}
	// A whole row must be one existing statement, never a component declaration
	// or an expression-bodied function wrapped in unrelated source.
	lineAt := func(at int) int { line, _ := scanner.GetECMALineAndUTF16CharacterOfPosition(source, at); return line }
	rowCost := map[int]int{}
	safe := func(n *ast.Node) bool {
		if !ast.IsExpressionStatement(n) && !ast.IsReturnStatement(n) &&
			!(ast.IsVariableStatement(n) && ast.GetContainingFunction(n) != owner) {
			return false
		}
		from := start(n)
		if n.End()-from > 360 || (n.End() > lo && from <= hi) {
			return false
		}
		// The consumer receives a whole line, not just this AST node.
		begin := from
		for begin > 0 && from-begin <= 360 && text[begin-1] != '\n' && text[begin-1] != '\r' {
			begin--
		}
		stop := n.End()
		for stop < len(text) && stop-begin <= 360 && text[stop] != '\n' && text[stop] != '\r' {
			stop++
		}
		// Java counts the terminating CRLF in its 360 UTF-16 unit limit.
		if stop-begin > 358 {
			return false
		}
		// Rows go to the model whole. Do not smuggle a second statement along
		// with an approved call or capture source from a sibling on the same line.
		leading := strings.TrimSpace(text[begin:from])
		trailing := strings.TrimSpace(text[n.End():stop])
		if leading != "" || (trailing != "" && trailing != ";") {
			return false
		}
		chunk := text[begin:stop]
		if strings.ContainsAny(chunk, "`'\"\r\n\u2028\u2029") || strings.Contains(chunk, "//") || strings.Contains(chunk, "/*") {
			return false
		}
		// Bytes conservatively bound UTF-16 units. Reserve room for the
		// broker's line label and separator even for adjacent rows.
		rowCost[lineAt(from)+1] = len(chunk) + 24
		return true
	}

	// A sibling handler can use bindings invisible to the target (including
	// destructured locals and block shadows). Compare symbols, not spellings.
	// At most one adjacent local const may supply the call's private input.
	visible := func(name string) *ast.Symbol {
		if handler == owner {
			return c.ResolveName(name, token, ast.SymbolFlagsValue, false)
		}
		// The failed body will be replaced. Its declarations disappear, but
		// parameters, including destructured parameters, remain in scope.
		if sym := c.ResolveName(name, handler, ast.SymbolFlagsValue, false); sym != nil {
			for _, decl := range sym.Declarations {
				if ast.IsParameterDeclaration(ast.GetRootDeclaration(decl)) && ast.GetContainingFunction(decl) == handler {
					return sym
				}
			}
		}
		return c.ResolveName(name, handler.Parent, ast.SymbolFlagsValue, false)
	}
	closed := func(stmt *ast.Node, local *ast.Symbol) bool {
		if !safe(stmt) {
			return false
		}
		var unsafe ast.Visitor
		unsafe = func(q *ast.Node) bool {
			if unsafeExample(q) || ast.IsFunctionLike(q) || ast.IsBindingElement(q) ||
				q.Kind == ast.KindThisKeyword || q.Kind == ast.KindSuperKeyword {
				return true
			}
			if ast.IsVariableDeclaration(q) {
				if !ast.IsVarConst(q) || !ast.IsIdentifier(q.Name()) || q.AsVariableDeclaration().Initializer == nil ||
					visible(q.Name().Text()) != nil {
					return true
				}
			}
			if ast.IsIdentifier(q) && !ast.IsIdentifierName(q) && !(ast.IsVariableDeclaration(q.Parent) && q.Parent.Name() == q) {
				sym := c.ResolveName(q.Text(), q, ast.SymbolFlagsValue, false)
				return sym == nil || (sym != local && sym != visible(q.Text()))
			}
			return q.ForEachChild(unsafe)
		}
		return !unsafe(stmt)
	}
	statement := func(n *ast.Node) *ast.Node {
		for n.Parent != nil && !ast.IsStatement(n) && !ast.IsFunctionLike(n) {
			if ast.IsAssignmentTarget(n) {
				return nil
			}
			n = n.Parent
		}
		return n
	}
	// Collect dependencies and follow-up effects atomically, in source order.
	example := func(stmt *ast.Node, call bool) []int {
		if !safe(stmt) {
			return nil
		}
		line := lineAt(start(stmt))
		rows := []int{line + 1}
		if !call || !ast.IsBlock(stmt.Parent) {
			if closed(stmt, nil) {
				return rows
			}
			return nil
		}
		siblings := stmt.Parent.AsBlock().Statements.Nodes
		i := sort.Search(len(siblings), func(i int) bool { return siblings[i].Pos() >= stmt.Pos() })
		if i == len(siblings) || siblings[i] != stmt {
			return nil
		}
		adjacent := func(a, b *ast.Node) bool {
			return lineAt(start(a))+1 == lineAt(start(b)) && strings.TrimSpace(text[a.End():start(b)]) == ""
		}
		var local *ast.Symbol
		if !closed(stmt, nil) {
			if i == 0 {
				return nil
			}
			prev := siblings[i-1]
			if !ast.IsVariableStatement(prev) || !adjacent(prev, stmt) || !closed(prev, nil) {
				return nil
			}
			decls := prev.AsVariableStatement().DeclarationList.AsVariableDeclarationList().Declarations.Nodes
			if len(decls) != 1 {
				return nil
			}
			local = c.GetSymbolAtLocation(decls[0].Name())
			if local == nil || !closed(stmt, local) {
				return nil
			}
			rows = []int{line, line + 1}
		}
		var mutates ast.Visitor
		mutates = func(n *ast.Node) bool { return unsafeExample(n) || n.ForEachChild(mutates) }
		for j := i + 1; j < len(siblings) && j <= i+3; j++ {
			next := siblings[j]
			if !ast.IsExpressionStatement(next) || !ast.IsCallExpression(next.Expression()) ||
				!adjacent(siblings[j-1], next) || !safe(next) {
				break
			}
			// Never detach an apparently safe prefix of a selected call chain
			// from an explicit mutation in the next call's arguments.
			if mutates(next) {
				return nil
			}
			if !closed(next, local) {
				break
			}
			rows = append(rows, line+1+j-i)
		}
		return rows
	}
	type site struct {
		at   int
		rows []int
		stmt *ast.Node
	}
	var hits [2][]site
	var scan ast.Visitor
	scan = func(n *ast.Node) bool {
		if n.End() < pos-24000 || n.Pos() > pos+24000 || (n == handler && handler != owner) {
			return false
		}
		if ast.IsFunctionLike(n) && ast.GetContainingFunction(n) != owner {
			return false
		}
		group := -1
		if ast.IsCallExpression(n) {
			fn := n.AsCallExpression().Expression
			if ast.IsPropertyAccessExpression(fn) && calls[fn.Name().Text()] {
				obj := fn.AsPropertyAccessExpression().Expression
				if ast.IsIdentifier(obj) && c.GetSymbolAtLocation(obj) == binding &&
					len(c.GetSignaturesOfType(c.GetNonNullableType(c.GetTypeAtLocation(fn)), checker.SignatureKindCall)) > 0 {
					group = 0
				}
			}
		} else if ast.IsIdentifier(n) && len(hidden) > 0 && !ast.IsDeclarationName(n) && hidden[c.GetSymbolAtLocation(n)] {
			group = 1
		}
		if group >= 0 {
			at := start(n)
			stmt := statement(n)
			if stmt != nil {
				call := group == 0 && ast.IsExpressionStatement(stmt) && stmt.Expression() == n
				if rows := example(stmt, call); len(rows) > 0 {
					hits[group] = append(hits[group], site{at, rows, stmt})
				}
			}
		}
		return n.ForEachChild(scan)
	}
	owner.ForEachChild(scan)
	distance := func(at int) int {
		if at < pos {
			return pos - at
		}
		return at - pos
	}
	var lines []int
	budget := 1600
	seen := map[int]bool{}
	for kind, group := range hits {
		sort.SliceStable(group, func(i, j int) bool { return distance(group[i].at) < distance(group[j].at) })
		added := 0
		for _, hit := range group {
			cost := 0
			for _, row := range hit.rows {
				if !seen[row] {
					cost += rowCost[row]
				}
			}
			if seen[lineAt(hit.at)+1] || len(lines)+len(hit.rows) > 10 || cost > budget {
				continue
			}
			budget -= cost
			// Only independent state reads, never the input of a call chain.
			if kind == 1 {
				if read := localRead(c, source, hit.stmt, hit.rows[0], lo, hi); read != nil {
					f.ReadBindings = append(f.ReadBindings, *read)
				}
			}
			for _, row := range hit.rows {
				if !seen[row] {
					lines = append(lines, row)
					seen[row] = true
				}
			}
			added++
			if added == 2 {
				break
			}
		}
	}
	return lines
}

// Return a block only if the diagnostic falls inside an arrow function body.
func callbackBody(source *ast.SourceFile, pos int) []int {
	token := astnav.GetTokenAtPosition(source, pos)
	if token == nil {
		return nil
	}
	fn := ast.GetContainingFunction(token)
	if fn == nil || !ast.IsArrowFunction(fn) || fn.Body() == nil || !ast.IsBlock(fn.Body()) {
		return nil
	}
	start := scanner.GetTokenPosOfNode(fn.Body(), source, false)
	end := fn.Body().End()
	if start >= pos || end <= pos || end-start > 14400 {
		return nil
	}
	// Translate byte offsets explicitly; the consumer splices Java UTF-16 ranges.
	offset := len(utf16.Encode([]rune(source.Text()[:start])))
	return []int{offset, offset + len(utf16.Encode([]rune(source.Text()[start:end])))}
}

// Suggest fixture spies for statements whose return value is discarded.
// Never treat an imported, ambient, dynamic or callback-local name as a spy.
func effectPath(c *checker.Checker, source *ast.SourceFile, callback, call *ast.Node) string {
	valid := func(s string) bool {
		return hintName(s) && s != "constructor" && s != "prototype" && s != "globalThis" && s != "eval"
	}
	target := call.AsCallExpression().Expression
	var path [4]string
	i := len(path) - 1
	root := target
	for ast.IsPropertyAccessExpression(root) {
		if i == 0 || !ast.IsIdentifier(root.Name()) || !valid(root.Name().Text()) {
			return ""
		}
		// Require declarations in this file for every segment, including
		// intermediate members. This rules out standard-library prototypes.
		sym := c.GetSymbolAtLocation(root.Name())
		if sym == nil || len(sym.Declarations) != 1 || ast.GetSourceFileOfNode(sym.Declarations[0]) != source {
			return ""
		}
		path[i] = root.Name().Text()
		i--
		root = root.AsPropertyAccessExpression().Expression
	}
	if !ast.IsIdentifier(root) || !valid(root.Text()) {
		return ""
	}
	symbol := c.GetSymbolAtLocation(root)
	if symbol == nil || len(symbol.Declarations) != 1 {
		return ""
	}
	decl := ast.GetRootDeclaration(symbol.Declarations[0])
	if !(ast.IsParameterDeclaration(decl) || ast.IsFunctionDeclaration(decl) || ast.IsVariableDeclaration(decl)) {
		return ""
	}
	// A local type annotation can mask a global or imported implementation.
	// Only trust direct local definitions, not aliases or factory return values.
	if ast.IsVariableDeclaration(decl) {
		init := decl.AsVariableDeclaration().Initializer
		if !ast.IsVarConst(decl) || !ast.IsIdentifier(decl.Name()) || init == nil {
			return ""
		}
		init = ast.SkipOuterExpressions(init, ast.OEKAll)
		if !ast.IsFunctionExpressionOrArrowFunction(init) && !ast.IsObjectLiteralExpression(init) {
			return ""
		}
	}
	owner := ast.GetContainingFunction(decl)
	if owner == nil || ast.FindAncestor(callback.Parent, func(n *ast.Node) bool { return n == owner }) == nil {
		return ""
	}
	typ := c.GetNonNullableType(c.GetTypeAtLocation(target))
	signatures := c.GetSignaturesOfType(typ, checker.SignatureKindCall)
	if len(signatures) != 1 || signatures[0].Declaration() == nil || ast.GetSourceFileOfNode(signatures[0].Declaration()) != source {
		return ""
	}
	path[i] = root.Text()
	return strings.Join(path[i:], ".")
}

func effectCalls(c *checker.Checker, source *ast.SourceFile, fn *ast.Node) []string {
	var paths []string
	seen := map[string]bool{}
	var visit ast.Visitor
	visit = func(n *ast.Node) bool {
		if ast.IsFunctionLike(n) || ast.IsClassLike(n) || ast.IsTypeNode(n) {
			return false
		}
		if ast.IsExpressionStatement(n) && ast.IsCallExpression(n.Expression()) {
			path := effectPath(c, source, fn, n.Expression())
			if path != "" && !seen[path] {
				seen[path] = true
				paths = append(paths, path)
			}
			return len(paths) == 8
		}
		return n.ForEachChild(visit)
	}
	fn.Body().ForEachChild(visit)
	return paths
}

func probeArrow(n *ast.Node) bool {
	if n == nil || !ast.IsArrowFunction(n) || n.Body() == nil || ast.IsAsyncFunction(n) || len(n.Parameters()) != 0 {
		return false
	}
	var ambient ast.Visitor
	ambient = func(q *ast.Node) bool {
		return q.Kind == ast.KindThisKeyword || q.Kind == ast.KindSuperKeyword || q.Kind == ast.KindMetaProperty ||
			(ast.IsIdentifier(q) && q.Text() == "arguments") || q.ForEachChild(ambient)
	}
	return !ambient(n.Body())
}

// Only a direct, non-interactive visual leaf may describe its parent.
// Never collect a label, JSX text, descendants or expression-derived names.
func visualCues(attrs *ast.Node) []string {
	open := attrs.Parent
	if !ast.IsJsxOpeningElement(open) || !ast.IsJsxElement(open.Parent) {
		return nil
	}
	var cues []string
	seen := map[string]bool{}
children:
	for _, child := range open.Parent.AsJsxElement().Children.Nodes {
		var tag, properties *ast.Node
		switch {
		case ast.IsJsxSelfClosingElement(child):
			element := child.AsJsxSelfClosingElement()
			tag, properties = element.TagName, element.Attributes
		case ast.IsJsxElement(child) && len(child.AsJsxElement().Children.Nodes) == 0:
			element := child.AsJsxElement().OpeningElement.AsJsxOpeningElement()
			tag, properties = element.TagName, element.Attributes
		default:
			continue
		}
		if !ast.IsIdentifier(tag) || strings.EqualFold(tag.Text(), "Text") {
			continue
		}
		// Validate all attributes before admitting even one cue. A trailing
		// spread or event binding could change the child's role or identity.
		names := map[string]bool{}
		var values []string
		for _, attr := range properties.AsJsxAttributes().Properties.Nodes {
			if !ast.IsJsxAttribute(attr) || !ast.IsIdentifier(attr.Name()) {
				continue children
			}
			key := attr.Name().Text()
			if names[key] || key == "testID" || strings.HasPrefix(key, "on") {
				continue children
			}
			names[key] = true
			value := attr.AsJsxAttribute().Initializer
			if key == "name" || key == "icon" || key == "iconName" {
				if value == nil || !ast.IsStringLiteral(value) || !cueName.MatchString(value.Text()) {
					continue children
				}
				values = append(values, value.Text())
			} else if value != nil && !ast.IsStringLiteral(value) {
				if !ast.IsJsxExpression(value) {
					continue children
				}
				js := value.AsJsxExpression()
				x := js.Expression
				if js.DotDotDotToken != nil || x == nil || !(ast.IsNumericLiteral(x) || x.Kind == ast.KindTrueKeyword || x.Kind == ast.KindFalseKeyword) {
					continue children
				}
			}
		}
		for _, cue := range values {
			if !seen[cue] {
				seen[cue] = true
				cues = append(cues, cue)
				if len(cues) == 4 {
					return cues
				}
			}
		}
	}
	return cues
}

type controlSite struct {
	scope    *ast.Node
	from, to int
	bindings []controlBinding
}

// Capture a literal identifier path only; even parenthesized expressions,
// optional chains, computed keys and token-splicing comments are excluded.
func bindingPath(file *ast.SourceFile, attr *ast.Node) string {
	value := attr.AsJsxAttribute().Initializer
	if value == nil || !ast.IsJsxExpression(value) {
		return ""
	}
	js := value.AsJsxExpression()
	if js.DotDotDotToken != nil || js.Expression == nil {
		return ""
	}
	var parts [4]string
	n := js.Expression
	for i := len(parts) - 1; i >= 0; i-- {
		token := n
		if ast.IsPropertyAccessExpression(n) && n.AsPropertyAccessExpression().QuestionDotToken == nil {
			token = n.Name()
		}
		if !ast.IsIdentifier(token) || !hintName(token.Text()) {
			return ""
		}
		switch token.Text() {
		case "globalThis", "eval", "arguments", "constructor", "prototype", "undefined", "NaN", "Infinity":
			return ""
		}
		parts[i] = token.Text()
		if token == n {
			path := strings.Join(parts[i:], ".")
			from := scanner.GetTokenPosOfNode(value, file, false)
			if len(path) <= 96 && strings.TrimSpace(file.Text()[from+1:value.End()-1]) == path {
				return path
			}
			return ""
		}
		n = n.AsPropertyAccessExpression().Expression
	}
	return ""
}

func controlled(file *ast.SourceFile, attrs *ast.Node) *controlSite {
	if !ast.IsIdentifier(attrs.Parent.TagName()) || ast.GetContainingFunction(attrs) == nil {
		return nil
	}
	site := &controlSite{scope: ast.GetEnclosingBlockScopeContainer(attrs)}
	hasValue, hasWriter := false, false
	for _, attr := range attrs.AsJsxAttributes().Properties.Nodes {
		prop := attr.Name().Text()
		switch prop {
		case "ref":
		case "value", "checked", "selected", "text", "selectedValue", "selectedIndex", "isChecked", "isSelected":
			hasValue = true
		default:
			if !writeProp.MatchString(prop) && prop != "onValueChange" && prop != "onSelect" {
				continue
			}
			hasWriter = true
		}
		// Up to 6 ASCII pairs of 32 + 96 bytes keep even 24 fully
		// populated targets below the broker's 32 KiB reply limit.
		expr := bindingPath(file, attr)
		if expr == "" || len(site.bindings) == 6 {
			return nil
		}
		if len(site.bindings) == 0 {
			site.from = scanner.GetTokenPosOfNode(attr, file, false)
		}
		site.bindings = append(site.bindings, controlBinding{prop, expr})
		site.to = attr.End()
	}
	if !hasValue || !hasWriter {
		return nil
	}
	return site
}

func nearbyBindings(sites []*controlSite, scope *ast.Node, at int) []controlBinding {
	var best []controlBinding
	distance := 1801
	for _, site := range sites {
		if site.scope != scope || site.from < at-1800 || site.to > at+1800 {
			continue
		}
		d := max(0, site.from-at, at-site.to)
		if d < distance {
			best, distance = site.bindings, d
		} else if d == distance {
			best = nil
		}
	}
	return best
}

// Parse only the unchanged installed file. Count IDs even on unusable tags so
// a second declaration cannot make an ambiguous ID look unique.
func locateTargets(text string, ids map[string]bool) result {
	file := parser.ParseSourceFile(ast.SourceFileParseOptions{FileName: "/input.tsx", Path: "/input.tsx"}, text, core.ScriptKindTSX)
	if len(file.Diagnostics()) != 0 || len(file.JSDiagnostics()) != 0 {
		return result{Errors: []finding{}}
	}
	counts := map[string]int{}
	// A braced value is never a target. An explicit alternative matching an
	// ID would still make a literal occurrence ambiguous.
	var countAlternatives ast.Visitor
	countAlternatives = func(n *ast.Node) bool {
		if (ast.IsStringLiteral(n) || ast.IsNoSubstitutionTemplateLiteral(n)) && ids[n.Text()] {
			counts[n.Text()]++
		}
		if ast.IsJsxAttributes(n) || ast.IsFunctionLike(n) {
			return false
		}
		return n.ForEachChild(countAlternatives)
	}
	var candidates []target
	var sites []*controlSite
	scopes := map[int]*ast.Node{}
	var visit ast.Visitor
	visit = func(n *ast.Node) bool {
		// A literal outside a direct JSX attribute can be the source of an
		// alias, including a conditional return or a variable declared after
		// the component. Prefer ordinary exploration to guessing its identity.
		if (ast.IsStringLiteral(n) || ast.IsNoSubstitutionTemplateLiteral(n)) &&
			!ast.IsJsxAttribute(n.Parent) && ids[n.Text()] {
			counts[n.Text()]++
		}
		if ast.IsJsxAttributes(n) {
			attrs := n.AsJsxAttributes().Properties.Nodes
			id := ""
			names := map[string]bool{}
			usable := true
			for _, attr := range attrs {
				if ast.IsJsxSpreadAttribute(attr) {
					attr.ForEachChild(countAlternatives)
					usable = false
					continue
				}
				if !ast.IsJsxAttribute(attr) || !ast.IsIdentifier(attr.Name()) {
					usable = false
					continue
				}
				name := attr.Name().Text()
				if names[name] {
					usable = false
				}
				names[name] = true
				value := attr.AsJsxAttribute().Initializer
				if name != "testID" || value == nil {
					continue
				}
				if ast.IsStringLiteral(value) {
					id = value.Text()
					if ids[id] {
						counts[id]++
					} else if decoded := html.UnescapeString(id); ids[decoded] {
						// A JSX entity may produce the same runtime ID. Only
						// raw static names can be offered as edit targets.
						counts[decoded]++
					}
				} else if ast.IsJsxExpression(value) {
					value.ForEachChild(countAlternatives)
				}
			}
			if usable {
				if site := controlled(file, n); site != nil {
					sites = append(sites, site)
				}
			}
			if usable && ids[id] && counts[id] == 1 {
				cues := visualCues(n)
				for _, attr := range attrs {
					event := attr.Name().Text()
					value := attr.AsJsxAttribute().Initializer
					if !controlEvent.MatchString(event) || value == nil || !ast.IsJsxExpression(value) {
						continue
					}
					js := value.AsJsxExpression()
					if js.DotDotDotToken != nil || !probeArrow(js.Expression) {
						continue
					}
					body := js.Expression.Body()
					start := scanner.GetTokenPosOfNode(body, file, false)
					if body.End() <= start || body.End()-start > 4*2600 {
						continue
					}
					scopes[start] = ast.GetEnclosingBlockScopeContainer(n)
					candidates = append(candidates, target{ID: id, Event: event, Start: start, End: body.End(), Cues: cues})
					if len(candidates) > 24 {
						return true
					}
				}
			}
		}
		return n.ForEachChild(visit)
	}
	if file.ForEachChild(visit) {
		return result{Errors: []finding{}}
	}
	// Convert byte offsets in one pass. The body of an outer arrow may
	// contain another element, so their endpoint order can be interleaved.
	points := make([]int, 0, 2*len(candidates))
	for _, candidate := range candidates {
		points = append(points, candidate.Start, candidate.End)
	}
	sort.Ints(points)
	offsets := map[int]int{}
	from, units := 0, 0
	for _, point := range points {
		for _, r := range text[from:point] {
			units += utf16.RuneLen(r)
		}
		offsets[point] = units
		from = point
	}
	selected := []target{}
	for _, candidate := range candidates {
		candidate.Bindings = nearbyBindings(sites, scopes[candidate.Start], candidate.Start)
		candidate.Start, candidate.End = offsets[candidate.Start], offsets[candidate.End]
		if counts[candidate.ID] == 1 && candidate.End-candidate.Start <= 2600 {
			selected = append(selected, candidate)
		}
	}
	return result{OK: true, Errors: []finding{}, Targets: &selected}
}

// Require the entire new splice to coincide with one parsed block. Converting
// only at rune boundaries prevents a span from bisecting a UTF-16 pair.
func verifyCallback(source *ast.SourceFile, raw string, c *checker.Checker, out *result) bool {
	a, b, ok := strings.Cut(raw, ":")
	if !ok {
		return false
	}
	start, e1 := strconv.Atoi(a)
	end, e2 := strconv.Atoi(b)
	if e1 != nil || e2 != nil || a != strconv.Itoa(start) || b != strconv.Itoa(end) || start < 0 || end <= start || end > maxSource {
		return false
	}
	lo, hi, offset := -1, -1, 0
	text := source.Text()
	for i, r := range text {
		if offset == start {
			lo = i
		}
		if offset == end {
			hi = i
			break
		}
		offset++
		if r > 0xffff {
			offset++
		}
	}
	if offset == end && hi < 0 {
		hi = len(text)
	}
	if lo < 0 || hi <= lo || text[lo] != '{' || text[hi-1] != '}' {
		return false
	}
	var find ast.Visitor
	find = func(n *ast.Node) bool {
		if n.Pos() > lo || n.End() < hi {
			return false
		}
		if ast.IsArrowFunction(n) && n.Body() != nil && ast.IsBlock(n.Body()) && n.Body().End() == hi && scanner.GetTokenPosOfNode(n.Body(), source, false) == lo {
			// A bare-body fixture cannot model a caller, event parameters or a promise.
			out.ProbeReady = probeArrow(n)
			if out.ProbeReady {
				out.EffectCalls = effectCalls(c, source, n)
			}
			return true
		}
		return n.ForEachChild(find)
	}
	return source.ForEachChild(find)
}

// Local diagnostic, not a TypeScript code. React hooks are bound to render,
// so a direct call inside a JSX callback would otherwise fail on interaction.
const hookInCallback = 90001

var hookName = regexp.MustCompile(`^use([A-Z0-9][A-Za-z0-9_$]*)?$`)
var eventName = regexp.MustCompile(`^on[A-Z]`)

// Resolve the actual imported declaration. An identically spelled local value,
// a type-only import or a similarly named package is not a React hook.
func reactHook(c *checker.Checker, call *ast.Node) (string, *ast.Node) {
	target := ast.SkipOuterExpressions(call.AsCallExpression().Expression, ast.OEKAll)
	base, site := target, target
	member := ""
	if ast.IsPropertyAccessExpression(target) {
		base = ast.SkipOuterExpressions(target.AsPropertyAccessExpression().Expression, ast.OEKAll)
		site = target.Name()
		member = site.Text()
	} else if ast.IsElementAccessExpression(target) {
		element := target.AsElementAccessExpression()
		if !ast.IsStringLiteral(element.ArgumentExpression) {
			return "", nil
		}
		base, site = ast.SkipOuterExpressions(element.Expression, ast.OEKAll), element.ArgumentExpression
		member = site.Text()
	}
	if !ast.IsIdentifier(base) {
		return "", nil
	}
	sym := c.GetSymbolAtLocation(base)
	if sym == nil || len(sym.Declarations) != 1 {
		return "", nil
	}
	decl := sym.Declarations[0]
	if ast.IsTypeOnlyImportDeclaration(decl) {
		return "", nil
	}
	if ast.IsImportSpecifier(decl) {
		origin := decl.AsImportSpecifier().PropertyName
		if origin == nil {
			origin = decl.Name()
		}
		if member == "" {
			member = origin.Text()
		} else if origin.Text() != "default" {
			return "", nil
		}
	} else if (!ast.IsNamespaceImport(decl) && !ast.IsImportClause(decl)) || member == "" {
		return "", nil
	}
	if !hookName.MatchString(member) || !identifier.MatchString(member) {
		return "", nil
	}
	imp := ast.FindAncestor(decl, ast.IsImportDeclaration)
	if imp == nil {
		return "", nil
	}
	module := imp.AsImportDeclaration().ModuleSpecifier
	if !ast.IsStringLiteral(module) || module.Text() != "react" {
		return "", nil
	}
	return member, site
}

// Limit diagnosis to actual JSX callback initializers and local functions
// directly passed as event handlers. Never execute or import proposed code.
func callbackHooks(c *checker.Checker, source *ast.SourceFile, report func(string, int)) {
	handlers := map[*ast.Node]bool{}
	var find ast.Visitor
	find = func(n *ast.Node) bool {
		if ast.IsJsxAttribute(n) && ast.IsIdentifier(n.Name()) && eventName.MatchString(n.Name().Text()) {
			value := n.AsJsxAttribute().Initializer
			if value != nil && ast.IsJsxExpression(value) && value.AsJsxExpression().Expression != nil {
				fn := ast.SkipOuterExpressions(value.AsJsxExpression().Expression, ast.OEKAll)
				if ast.IsIdentifier(fn) {
					if sym := c.GetSymbolAtLocation(fn); sym != nil && len(sym.Declarations) == 1 {
						decl := sym.Declarations[0]
						if ast.IsFunctionDeclaration(decl) {
							handlers[decl] = true
						} else if ast.IsVariableDeclaration(decl) && decl.AsVariableDeclaration().Initializer != nil {
							fn = ast.SkipOuterExpressions(decl.AsVariableDeclaration().Initializer, ast.OEKAll)
						}
					}
				}
				if ast.IsCallExpression(fn) {
					if hook, _ := reactHook(c, fn); hook == "useCallback" && len(fn.Arguments()) != 0 {
						fn = ast.SkipOuterExpressions(fn.Arguments()[0], ast.OEKAll)
					}
				}
				if ast.IsArrowFunction(fn) || ast.IsFunctionExpression(fn) {
					handlers[fn] = true
				}
			}
		}
		return n.ForEachChild(find)
	}
	source.ForEachChild(find)
	if len(handlers) == 0 {
		return
	}
	var scan ast.Visitor
	scan = func(n *ast.Node) bool {
		if ast.IsCallExpression(n) && handlers[ast.GetContainingFunction(n)] {
			if hook, site := reactHook(c, n); site != nil {
				report(hook, scanner.GetTokenPosOfNode(site, source, false))
			}
		}
		return n.ForEachChild(scan)
	}
	source.ForEachChild(scan)
}

type addHints func(string, *finding)

func inspect(filename, text, span string, out *result, visit func(identity, finding, addHints)) bool {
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
	if span != "" && !verifyCallback(source, span, checker, out) {
		return false
	}
	if filename == "input.tsx" {
		callbackHooks(checker, source, func(name string, pos int) {
			line, col := scanner.GetECMALineAndUTF16CharacterOfPosition(source, pos)
			f := finding{Code: hookInCallback, Line: line + 1, Column: int(col) + 1, Member: name}
			visit(identity{hookInCallback, name, ""}, f, func(_ string, target *finding) { target.Callback = callbackBody(source, pos) })
		})
	}
	for _, d := range diagnostics {
		if d.File() != source || (d.Code() != 2304 && d.Code() != 2552 && d.Code() != 2339 && d.Code() != 2551 && d.Code() != 2448 && d.Code() != 7022) {
			continue
		}
		line, col := scanner.GetECMALineAndUTF16CharacterOfPosition(source, d.Pos())
		f := finding{Code: d.Code(), Line: line + 1, Column: int(col) + 1}
		name := source.Text()[d.Pos():d.End()]
		if identifier.MatchString(name) {
			f.Member = name
		}
		args, _ := json.Marshal(d.MessageArgs())
		visit(identity{d.Code(), name, string(args)}, f, func(before string, target *finding) {
			target.Callback = callbackBody(source, d.Pos())
			if d.Code() == 2339 || d.Code() == 2551 {
				target.Available = memberHints(checker, source, d.Pos())
				target.UsageLines = target.usageLines(checker, source, d.Pos(), before)
			}
		})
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
	ids := map[string]bool{}
	fields, ok := readInput(r, ids)
	if !ok || !bundled.Embedded {
		return bad
	}
	if len(ids) != 0 {
		return locateTargets(fields["before"], ids)
	}
	file := "input" + path.Ext(fields["path"])
	counts := map[identity]int{}
	if !inspect(file, fields["before"], "", nil, func(k identity, _ finding, _ addHints) { counts[k]++ }) {
		return bad
	}
	out := result{OK: true, Errors: []finding{}}
	if !inspect(file, fields["after"], fields["callbackSpan"], &out, func(k identity, f finding, hints addHints) {
		if counts[k] > 0 {
			counts[k]--
			return
		}
		if len(out.Errors) < maxFindings {
			// Bound the response. Only the first new error feeds the repair prompt.
			if len(out.Errors) == 0 {
				hints(fields["before"], &f)
			}
			out.Errors = append(out.Errors, f)
		} else {
			out.OK = false
		}
	}) || !out.OK {
		return bad
	}
	out.CallbackVerified = fields["callbackSpan"] != ""
	if len(out.Errors) != 0 {
		out.EffectCalls = nil
	}
	return out
}

func main() {
	debug.SetTraceback("none")
	debug.SetMemoryLimit(192 << 20)
	runtime.GOMAXPROCS(2)
	_ = json.NewEncoder(os.Stdout).Encode(check(os.Stdin))
}
