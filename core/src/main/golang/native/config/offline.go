package config

import (
	"context"
	"fmt"
	"os"
	"runtime"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/dlclark/regexp2"
	"golang.org/x/sync/errgroup"

	"cfa/native/tunnel"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/adapter/provider"
	"github.com/metacubex/mihomo/common/convert"
	"github.com/metacubex/mihomo/common/structure"
	"github.com/metacubex/mihomo/common/yaml"
	"github.com/metacubex/mihomo/component/age"
	mihomoConfig "github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	T "github.com/metacubex/mihomo/tunnel"
)

const (
	// 与 mihomo Proxy.LastDelayForTestUrl 保持一致：未测速或超时统一使用 0xffff。
	offlineDelayTimeout = 0xffff
	// 离线直连测速的单节点超时时间与最大并发数。
	offlineTestTimeout = 5 * time.Second
	offlineTestLimit   = 8
)

type offlineDelayKey struct {
	profilePath string
	nodeName    string
}

var (
	offlineDelayMu    sync.RWMutex
	offlineDelayCache = make(map[offlineDelayKey]int)
	// 保护离线解密期间对全局 Age 密钥的临时设置，避免并发读取串 key。
	offlineAgeMu sync.Mutex
)

// offlineNode 保存离线解析出的单个节点或分组基础信息。
type offlineNode struct {
	name    string
	rawType string
	typ     string
	isGroup bool
	mapping map[string]any
}

// offlineSnapshot 保存单次离线配置解析后的完整只读视图，不修改运行中 tunnel 状态。
type offlineSnapshot struct {
	mode            T.TunnelMode
	subtitlePattern *regexp2.Regexp
	allProxyNames   []string
	rawProxyOrder   []string
	allProviders    []string
	nodes           map[string]*offlineNode
	providerNodes   map[string][]*offlineNode
	groups          []outboundgroup.GroupCommonOption
	groupByName     map[string]outboundgroup.GroupCommonOption
}

type offlineOverrideProxyNameSchema struct {
	Pattern *regexp2.Regexp `provider:"pattern"`
	Target  string          `provider:"target"`
}

type offlineProviderOverrideSchema struct {
	TFO            *bool   `provider:"tfo,omitempty"`
	MPTcp          *bool   `provider:"mptcp,omitempty"`
	UDP            *bool   `provider:"udp,omitempty"`
	UDPOverTCP     *bool   `provider:"udp-over-tcp,omitempty"`
	Up             *string `provider:"up,omitempty"`
	Down           *string `provider:"down,omitempty"`
	DialerProxy    *string `provider:"dialer-proxy,omitempty"`
	SkipCertVerify *bool   `provider:"skip-cert-verify,omitempty"`
	NameCertVerify *string `provider:"name-cert-verify,omitempty"`
	Interface      *string `provider:"interface-name,omitempty"`
	RoutingMark    *int    `provider:"routing-mark,omitempty"`
	IPVersion      *string `provider:"ip-version,omitempty"`

	AdditionalPrefix *string                          `provider:"additional-prefix,omitempty"`
	AdditionalSuffix *string                          `provider:"additional-suffix,omitempty"`
	ProxyName        []offlineOverrideProxyNameSchema `provider:"proxy-name,omitempty"`
	OverrideExpr     []provider.OverrideExpr          `provider:"override-expr,omitempty"`
}

type offlineProxyProviderSchema struct {
	Type          string                        `provider:"type"`
	Path          string                        `provider:"path,omitempty"`
	Filter        string                        `provider:"filter,omitempty"`
	ExcludeFilter string                        `provider:"exclude-filter,omitempty"`
	ExcludeType   string                        `provider:"exclude-type,omitempty"`
	DialerProxy   string                        `provider:"dialer-proxy,omitempty"`
	Payload       []map[string]any              `provider:"payload,omitempty"`
	AgeSecretKey  string                        `provider:"age-secret-key,omitempty"`
	Override      offlineProviderOverrideSchema `provider:"override,omitempty"`
}

// QueryOfflineProxyGroupNames 离线解析指定配置目录中的可见代理分组名列表。
// 不调用 hub.ApplyConfig，也不会修改运行中的 tunnel 全局状态。
func QueryOfflineProxyGroupNames(profilePath string, excludeNotSelectable bool, ageSecretKey string) []string {
	snapshot, err := buildOfflineSnapshot(profilePath, ageSecretKey)
	if err != nil {
		log.Warnln("[Offline] query group names failed for `%s`: %s", profilePath, err.Error())
		return []string{}
	}

	result := make([]string, 0, len(snapshot.groups)+1)

	// 全局模式下优先展示 GLOBAL 分组，对齐在线模式行为。
	if snapshot.mode == T.Global {
		if globalOpt, ok := snapshot.groupByName["GLOBAL"]; !ok || !globalOpt.Hidden {
			result = append(result, "GLOBAL")
		}
	}

	for _, g := range snapshot.groups {
		if g.Hidden {
			continue
		}
		if g.Name == "GLOBAL" && snapshot.mode == T.Global {
			continue
		}
		if excludeNotSelectable && !strings.EqualFold(g.Type, "select") {
			continue
		}
		result = append(result, g.Name)
	}

	return result
}

// QueryOfflineProxyGroup 离线解析指定分组内的节点列表，并结合进程内延迟缓存按指定方式排序。
func QueryOfflineProxyGroup(profilePath, groupName string, sortMode tunnel.SortMode, ageSecretKey string) *tunnel.ProxyGroup {
	snapshot, err := buildOfflineSnapshot(profilePath, ageSecretKey)
	if err != nil {
		log.Warnln("[Offline] query group `%s` failed for `%s`: %s", groupName, profilePath, err.Error())
		return nil
	}

	groupOpt, ok := snapshot.groupByName[groupName]
	if !ok {
		log.Warnln("[Offline] query group `%s`: not found", groupName)
		return nil
	}

	members := resolveOfflineGroupMembers(snapshot, groupOpt)
	proxies := make([]*tunnel.Proxy, 0, len(members))

	for _, member := range members {
		title := member.name
		subtitle := member.typ

		if snapshot.subtitlePattern != nil && !member.isGroup {
			runes := []rune(member.name)
			match, matchErr := snapshot.subtitlePattern.FindRunesMatch(runes)
			if matchErr == nil && match != nil {
				title = string(runes[:match.Index]) + string(runes[match.Index+match.Length:])
				subtitle = string(runes[match.Index : match.Index+match.Length])
			}
		}

		proxies = append(proxies, &tunnel.Proxy{
			Name:     member.name,
			Title:    strings.TrimSpace(title),
			Subtitle: strings.TrimSpace(subtitle),
			Type:     member.typ,
			Delay:    getOfflineDelay(profilePath, member.name),
			IsGroup:  member.isGroup,
		})
	}

	groupType := canonicalGroupType(groupOpt.Type)

	// 记录默认顺序下的首个节点名，排序后若数据库无用户选择记录则回退该默认值；
	// LoadBalance 在线模式没有单一生效节点，离线模式同样保持空 now。
	defaultNow := ""
	if len(proxies) > 0 && groupType != "LoadBalance" {
		defaultNow = proxies[0].Name
	}

	switch sortMode {
	case tunnel.Title:
		sort.SliceStable(proxies, func(i, j int) bool {
			return strings.Compare(proxies[i].Title, proxies[j].Title) < 0
		})
	case tunnel.Delay:
		sort.SliceStable(proxies, func(i, j int) bool {
			return proxies[i].Delay < proxies[j].Delay
		})
	case tunnel.Default:
	default:
	}

	return &tunnel.ProxyGroup{
		Type:    groupType,
		Now:     defaultNow,
		Fixed:   "",
		Proxies: proxies,
	}
}

// OfflineHealthCheck 对离线分组关联的实际代理节点执行直连 URLTest 测速，并将结果写入进程内延迟缓存。
// 测试过程中只构造临时代理实例，完成后立即 Close 释放资源，绝不影响 tunnel 运行状态。
func OfflineHealthCheck(profilePath, groupName, ageSecretKey string) {
	snapshot, err := buildOfflineSnapshot(profilePath, ageSecretKey)
	if err != nil {
		log.Warnln("[Offline] health check `%s` load failed: %s", groupName, err.Error())
		return
	}

	if _, ok := snapshot.groupByName[groupName]; !ok {
		log.Warnln("[Offline] health check `%s`: group not found", groupName)
		return
	}

	var targets []*offlineNode
	visitedGroups := make(map[string]struct{})
	seenNodes := make(map[string]struct{})
	collectOfflineTestableNodes(snapshot, groupName, visitedGroups, seenNodes, &targets)

	if len(targets) == 0 {
		log.Debugln("[Offline] health check `%s`: no testable proxy nodes", groupName)
		return
	}

	eg := new(errgroup.Group)
	eg.SetLimit(offlineTestLimit)

	for _, node := range targets {
		target := node
		eg.Go(func() error {
			testOfflineSingleNode(profilePath, target)
			return nil
		})
	}

	_ = eg.Wait()

	// 若当前分组包含子分组，汇总子分组下可测节点的最小有效延迟，方便父分组卡片立即展示测速结果。
	updateOfflineChildGroupDelays(profilePath, snapshot, groupName)

	runtime.GC()
}

func updateOfflineChildGroupDelays(profilePath string, snapshot *offlineSnapshot, rootGroup string) {
	rootOpt, ok := snapshot.groupByName[rootGroup]
	if !ok {
		return
	}

	memo := make(map[string]int)
	visiting := make(map[string]bool)

	var resolveMinDelay func(name string) int
	resolveMinDelay = func(name string) int {
		if cached, hit := memo[name]; hit {
			return cached
		}
		if visiting[name] {
			return offlineDelayTimeout
		}
		visiting[name] = true
		defer func() { visiting[name] = false }()

		opt, exists := snapshot.groupByName[name]
		if !exists {
			return offlineDelayTimeout
		}

		best := offlineDelayTimeout
		for _, member := range resolveOfflineGroupMembers(snapshot, opt) {
			var d int
			if member.isGroup {
				d = resolveMinDelay(member.name)
			} else if member.mapping != nil && !isNonTestableOfflineType(member.rawType) {
				d = getOfflineDelay(profilePath, member.name)
			} else {
				continue
			}

			if d > 0 && d < best {
				best = d
			}
		}

		memo[name] = best
		setOfflineDelay(profilePath, name, best)
		return best
	}

	for _, member := range resolveOfflineGroupMembers(snapshot, rootOpt) {
		if member.isGroup {
			resolveMinDelay(member.name)
		}
	}
}

func testOfflineSingleNode(profilePath string, node *offlineNode) {
	defer func() {
		if recovered := recover(); recovered != nil {
			log.Warnln("[Offline] health check `%s` panic recovered: %v", node.name, recovered)
			setOfflineDelay(profilePath, node.name, offlineDelayTimeout)
		}
	}()

	proxy, err := adapter.ParseProxy(cloneProxyMapping(node.mapping))
	if err != nil {
		log.Warnln("[Offline] parse proxy `%s` failed: %s", node.name, err.Error())
		setOfflineDelay(profilePath, node.name, offlineDelayTimeout)
		return
	}
	defer func() {
		_ = proxy.Close()
	}()

	ctx, cancel := context.WithTimeout(context.Background(), offlineTestTimeout)
	defer cancel()

	delay, err := proxy.URLTest(ctx, C.DefaultTestURL, nil)
	if err != nil || delay == 0 {
		log.Debugln("[Offline] URLTest `%s` failed: %v", node.name, err)
		setOfflineDelay(profilePath, node.name, offlineDelayTimeout)
		return
	}

	setOfflineDelay(profilePath, node.name, int(delay))
	log.Debugln("[Offline] URLTest `%s` delay: %d ms", node.name, delay)
}

func loadOfflineRawConfig(profilePath, ageSecretKey string) (*mihomoConfig.RawConfig, error) {
	if profilePath == "" {
		return nil, fmt.Errorf("empty profile path")
	}

	offlineAgeMu.Lock()
	defer offlineAgeMu.Unlock()

	if ageSecretKey != "" {
		SetGlobalSecretKeys(ageSecretKey)
	} else {
		SetGlobalSecretKeys()
	}

	return UnmarshalAndPatch(profilePath)
}

func buildOfflineSnapshot(profilePath, ageSecretKey string) (*offlineSnapshot, error) {
	rawCfg, err := loadOfflineRawConfig(profilePath, ageSecretKey)
	if err != nil {
		return nil, err
	}

	snapshot := &offlineSnapshot{
		mode:          rawCfg.Mode,
		nodes:         make(map[string]*offlineNode),
		providerNodes: make(map[string][]*offlineNode),
		groupByName:   make(map[string]outboundgroup.GroupCommonOption),
	}

	if pattern := rawCfg.ClashForAndroid.UiSubtitlePattern; pattern != "" {
		if compiled, compileErr := regexp2.Compile(pattern, regexp2.IgnoreCase|regexp2.Compiled); compileErr == nil {
			snapshot.subtitlePattern = compiled
		}
	}

	// 注册 Mihomo 内置策略节点，确保分组引用 DIRECT/REJECT 等时可正确展示。
	registerBuiltinOfflineNodes(snapshot.nodes)

	// 解析配置文件内 proxies 列表。
	for _, mapping := range rawCfg.Proxy {
		name, ok := mapping["name"].(string)
		if !ok || name == "" {
			continue
		}
		if _, exists := snapshot.nodes[name]; exists {
			continue
		}

		rawType, _ := mapping["type"].(string)
		snapshot.nodes[name] = &offlineNode{
			name:    name,
			rawType: rawType,
			typ:     canonicalProxyType(rawType),
			isGroup: false,
			mapping: mapping,
		}
		snapshot.allProxyNames = append(snapshot.allProxyNames, name)
		snapshot.rawProxyOrder = append(snapshot.rawProxyOrder, name)
	}

	// 解析本地已缓存或内联的 proxy-providers，未缓存的远程文件安全跳过。
	for providerName, providerMapping := range rawCfg.ProxyProvider {
		if providerName == provider.ReservedName {
			continue
		}
		snapshot.allProviders = append(snapshot.allProviders, providerName)

		nodes := loadOfflineProviderNodes(providerName, providerMapping, ageSecretKey)
		if len(nodes) == 0 {
			continue
		}

		snapshot.providerNodes[providerName] = nodes
		for _, node := range nodes {
			if _, exists := snapshot.nodes[node.name]; !exists {
				snapshot.nodes[node.name] = node
			}
		}
	}

	sort.Strings(snapshot.allProxyNames)
	sort.Strings(snapshot.allProviders)

	// 按配置文件原始顺序解析 proxy-groups。
	groupDecoder := structure.NewDecoder(structure.Option{TagName: "group", WeaklyTypedInput: true})
	hasGlobal := false

	for _, mapping := range rawCfg.ProxyGroup {
		opt := outboundgroup.GroupCommonOption{Lazy: true}
		if decodeErr := groupDecoder.Decode(mapping, &opt); decodeErr != nil {
			log.Warnln("[Offline] skip invalid proxy group: %s", decodeErr.Error())
			continue
		}
		if opt.Name == "" || opt.Type == "" {
			continue
		}
		if opt.Name == "GLOBAL" {
			hasGlobal = true
		}

		snapshot.groups = append(snapshot.groups, opt)
		snapshot.groupByName[opt.Name] = opt
		snapshot.nodes[opt.Name] = &offlineNode{
			name:    opt.Name,
			rawType: opt.Type,
			typ:     canonicalGroupType(opt.Type),
			isGroup: true,
		}
	}

	// 若未显式声明 GLOBAL 分组，按 mihomo 规则合成默认 GLOBAL 分组以支持全局模式查询。
	if !hasGlobal {
		globalMembers := make([]string, 0, 2+len(snapshot.rawProxyOrder)+len(snapshot.groups))
		globalMembers = append(globalMembers, "DIRECT", "REJECT")
		for _, name := range snapshot.rawProxyOrder {
			if node := snapshot.nodes[name]; node != nil && (node.typ == "Pass" || node.typ == "PassRule") {
				continue
			}
			globalMembers = append(globalMembers, name)
		}
		for _, g := range snapshot.groups {
			if g.Name == "GLOBAL" {
				continue
			}
			globalMembers = append(globalMembers, g.Name)
		}

		snapshot.groupByName["GLOBAL"] = outboundgroup.GroupCommonOption{
			Name:    "GLOBAL",
			Type:    "select",
			Proxies: globalMembers,
		}
	}

	return snapshot, nil
}

func loadOfflineProviderNodes(providerName string, mapping map[string]any, globalAgeKey string) []*offlineNode {
	decoder := structure.NewDecoder(structure.Option{TagName: "provider", WeaklyTypedInput: true})
	schema := &offlineProxyProviderSchema{}
	if err := decoder.Decode(mapping, schema); err != nil {
		log.Warnln("[Offline] decode proxy provider `%s` failed: %s", providerName, err.Error())
		return nil
	}

	var rawProxies []map[string]any

	switch strings.ToLower(schema.Type) {
	case "inline":
		rawProxies = schema.Payload
	case "file", "http":
		if schema.Path != "" {
			buf, err := os.ReadFile(schema.Path)
			if err == nil {
				parsed, parseErr := parseOfflineProviderBytes(buf, schema.AgeSecretKey, globalAgeKey)
				if parseErr != nil {
					log.Warnln("[Offline] parse provider file `%s` failed: %s", providerName, parseErr.Error())
				} else {
					rawProxies = parsed
				}
			} else {
				log.Debugln("[Offline] provider `%s` local cache not found, skip: %s", providerName, err.Error())
			}
		}
		if len(rawProxies) == 0 && len(schema.Payload) > 0 {
			rawProxies = schema.Payload
		}
	default:
		return nil
	}

	if len(rawProxies) == 0 {
		return nil
	}

	excludeTypes := splitNonEmpty(schema.ExcludeType, "|")
	excludeFilterRegs := compileRegexList(schema.ExcludeFilter)
	filterRegs := compileRegexList(schema.Filter)
	if len(filterRegs) == 0 {
		filterRegs = []*regexp2.Regexp{nil}
	}

	nodes := make([]*offlineNode, 0, len(rawProxies))
	seen := make(map[string]struct{}, len(rawProxies))

	for _, filterReg := range filterRegs {
		for _, item := range rawProxies {
			rawType, _ := item["type"].(string)
			name, ok := item["name"].(string)
			if !ok || name == "" {
				continue
			}

			if len(excludeTypes) > 0 && matchExcludeType(excludeTypes, rawType, canonicalProxyType(rawType)) {
				continue
			}
			if matchAnyRegex(excludeFilterRegs, name) {
				continue
			}
			if filterReg != nil {
				if matched, _ := filterReg.MatchString(name); !matched {
					continue
				}
			}
			if _, exists := seen[name]; exists {
				continue
			}
			seen[name] = struct{}{}

			cloned := cloneProxyMapping(item)
			if schema.DialerProxy != "" {
				cloned["dialer-proxy"] = schema.DialerProxy
			}
			if err := schema.Override.apply(cloned); err != nil {
				log.Warnln("[Offline] provider `%s` override proxy `%s` failed: %s", providerName, name, err.Error())
				continue
			}

			finalName, ok := cloned["name"].(string)
			if !ok || finalName == "" {
				continue
			}
			finalRawType, _ := cloned["type"].(string)

			nodes = append(nodes, &offlineNode{
				name:    finalName,
				rawType: finalRawType,
				typ:     canonicalProxyType(finalRawType),
				isGroup: false,
				mapping: cloned,
			})
		}
	}

	return nodes
}

func parseOfflineProviderBytes(buf []byte, providerAgeKey, globalAgeKey string) ([]map[string]any, error) {
	decrypted, err := age.DecryptBytes(buf, providerAgeKey, globalAgeKey)
	if err != nil {
		return nil, err
	}

	proxySchema := &provider.ProxySchema{}
	yamlErr := yaml.Unmarshal(decrypted, proxySchema)
	if yamlErr == nil && proxySchema.Proxies != nil {
		return proxySchema.Proxies, nil
	}

	converted, convErr := convert.ConvertsV2Ray(decrypted)
	if convErr == nil {
		return converted, nil
	}

	if yamlErr != nil {
		return nil, fmt.Errorf("%w, %w", yamlErr, convErr)
	}
	return nil, convErr
}

func (o *offlineProviderOverrideSchema) apply(mapping map[string]any) error {
	if o.TFO != nil {
		mapping["tfo"] = *o.TFO
	}
	if o.MPTcp != nil {
		mapping["mptcp"] = *o.MPTcp
	}
	if o.UDP != nil {
		mapping["udp"] = *o.UDP
	}
	if o.UDPOverTCP != nil {
		mapping["udp-over-tcp"] = *o.UDPOverTCP
	}
	if o.Up != nil {
		mapping["up"] = *o.Up
	}
	if o.Down != nil {
		mapping["down"] = *o.Down
	}
	if o.DialerProxy != nil {
		mapping["dialer-proxy"] = *o.DialerProxy
	}
	if o.SkipCertVerify != nil {
		mapping["skip-cert-verify"] = *o.SkipCertVerify
	}
	if o.NameCertVerify != nil {
		mapping["name-cert-verify"] = *o.NameCertVerify
	}
	if o.Interface != nil {
		mapping["interface-name"] = *o.Interface
	}
	if o.RoutingMark != nil {
		mapping["routing-mark"] = *o.RoutingMark
	}
	if o.IPVersion != nil {
		mapping["ip-version"] = *o.IPVersion
	}

	for _, expr := range o.ProxyName {
		if expr.Pattern == nil {
			continue
		}
		name, ok := mapping["name"].(string)
		if !ok {
			continue
		}
		newName, err := expr.Pattern.Replace(name, expr.Target, 0, -1)
		if err != nil {
			return err
		}
		mapping["name"] = newName
	}
	if o.AdditionalPrefix != nil {
		if name, ok := mapping["name"].(string); ok {
			mapping["name"] = *o.AdditionalPrefix + name
		}
	}
	if o.AdditionalSuffix != nil {
		if name, ok := mapping["name"].(string); ok {
			mapping["name"] = name + *o.AdditionalSuffix
		}
	}
	for _, expr := range o.OverrideExpr {
		if err := expr.Apply(mapping); err != nil {
			return err
		}
	}

	return nil
}

func resolveOfflineGroupMembers(snapshot *offlineSnapshot, opt outboundgroup.GroupCommonOption) []*offlineNode {
	includeAllProxies := opt.IncludeAll || opt.IncludeAllProxies
	includeAllProviders := opt.IncludeAll || opt.IncludeAllProviders

	useProviders := opt.Use
	if includeAllProviders {
		useProviders = snapshot.allProviders
	}

	filterRegs := compileRegexList(opt.Filter)
	excludeFilterRegs := compileRegexList(opt.ExcludeFilter)
	excludeTypes := splitNonEmpty(opt.ExcludeType, "|")

	// 1. 收集分组显式列出的 proxies 及 include-all-proxies 节点。
	directMembers := make([]*offlineNode, 0, len(opt.Proxies))
	directSeen := make(map[string]struct{}, len(opt.Proxies))
	for _, name := range opt.Proxies {
		if node, ok := snapshot.nodes[name]; ok {
			directMembers = append(directMembers, node)
			directSeen[name] = struct{}{}
		}
	}

	if includeAllProxies {
		if len(filterRegs) > 0 {
			for _, filterReg := range filterRegs {
				for _, name := range snapshot.allProxyNames {
					if matched, _ := filterReg.MatchString(name); matched {
						if _, exists := directSeen[name]; !exists {
							directSeen[name] = struct{}{}
							if node, ok := snapshot.nodes[name]; ok {
								directMembers = append(directMembers, node)
							}
						}
					}
				}
			}
		} else {
			for _, name := range snapshot.allProxyNames {
				if _, exists := directSeen[name]; !exists {
					directSeen[name] = struct{}{}
					if node, ok := snapshot.nodes[name]; ok {
						directMembers = append(directMembers, node)
					}
				}
			}
		}
	}

	// 2. 收集 use 引用的本地 proxy-providers 节点，并按分组 filter 过滤与排序。
	providerMembers := make([]*offlineNode, 0)
	for _, providerName := range useProviders {
		pNodes := snapshot.providerNodes[providerName]
		if len(pNodes) == 0 {
			continue
		}

		if len(filterRegs) == 0 {
			providerMembers = append(providerMembers, pNodes...)
			continue
		}

		matchedSet := make(map[string]struct{})
		for _, filterReg := range filterRegs {
			for _, node := range pNodes {
				if matched, _ := filterReg.MatchString(node.name); matched {
					if _, exists := matchedSet[node.name]; !exists {
						matchedSet[node.name] = struct{}{}
						providerMembers = append(providerMembers, node)
					}
				}
			}
		}
	}

	// 多个 provider 且多个 filter 时，按 filter 顺序整体重排，对齐 mihomo GroupBase 逻辑。
	if len(useProviders) > 1 && len(filterRegs) > 1 && len(providerMembers) > 0 {
		reordered := make([]*offlineNode, 0, len(providerMembers))
		seen := make(map[string]struct{}, len(providerMembers))
		for _, filterReg := range filterRegs {
			for _, node := range providerMembers {
				if matched, _ := filterReg.MatchString(node.name); matched {
					if _, exists := seen[node.name]; !exists {
						seen[node.name] = struct{}{}
						reordered = append(reordered, node)
					}
				}
			}
		}
		for _, node := range providerMembers {
			if _, exists := seen[node.name]; !exists {
				seen[node.name] = struct{}{}
				reordered = append(reordered, node)
			}
		}
		providerMembers = reordered
	}

	// 3. 合并直属节点与 provider 节点，统一应用 exclude-filter 与 exclude-type。
	combined := make([]*offlineNode, 0, len(directMembers)+len(providerMembers))
	combined = append(combined, directMembers...)
	combined = append(combined, providerMembers...)

	if len(excludeFilterRegs) > 0 {
		filtered := make([]*offlineNode, 0, len(combined))
		for _, node := range combined {
			if matchAnyRegex(excludeFilterRegs, node.name) {
				continue
			}
			filtered = append(filtered, node)
		}
		combined = filtered
	}

	if len(excludeTypes) > 0 {
		filtered := make([]*offlineNode, 0, len(combined))
		for _, node := range combined {
			if matchExcludeType(excludeTypes, node.rawType, node.typ) {
				continue
			}
			filtered = append(filtered, node)
		}
		combined = filtered
	}

	if len(combined) == 0 {
		fallbackName := opt.EmptyFallback
		if fallbackName == "" {
			fallbackName = "COMPATIBLE"
		}
		if fallbackNode, ok := snapshot.nodes[fallbackName]; ok {
			return []*offlineNode{fallbackNode}
		}
	}

	return combined
}

func collectOfflineTestableNodes(
	snapshot *offlineSnapshot,
	groupName string,
	visitedGroups map[string]struct{},
	seenNodes map[string]struct{},
	targets *[]*offlineNode,
) {
	if _, visited := visitedGroups[groupName]; visited {
		return
	}
	visitedGroups[groupName] = struct{}{}

	groupOpt, ok := snapshot.groupByName[groupName]
	if !ok {
		return
	}

	members := resolveOfflineGroupMembers(snapshot, groupOpt)
	for _, member := range members {
		if member.isGroup {
			collectOfflineTestableNodes(snapshot, member.name, visitedGroups, seenNodes, targets)
			continue
		}
		if member.mapping == nil || isNonTestableOfflineType(member.rawType) {
			continue
		}
		if _, exists := seenNodes[member.name]; exists {
			continue
		}
		seenNodes[member.name] = struct{}{}
		*targets = append(*targets, member)
	}
}

func registerBuiltinOfflineNodes(nodes map[string]*offlineNode) {
	builtins := []struct {
		name    string
		rawType string
		typ     string
	}{
		{name: "DIRECT", rawType: "direct", typ: "Direct"},
		{name: "REJECT", rawType: "reject", typ: "Reject"},
		{name: "REJECT-DROP", rawType: "reject-drop", typ: "RejectDrop"},
		{name: "COMPATIBLE", rawType: "compatible", typ: "Compatible"},
		{name: "PASS", rawType: "pass", typ: "Pass"},
		{name: "PASS-RULE", rawType: "pass-rule", typ: "PassRule"},
	}

	for _, item := range builtins {
		nodes[item.name] = &offlineNode{
			name:    item.name,
			rawType: item.rawType,
			typ:     item.typ,
			isGroup: false,
		}
	}
}

func isNonTestableOfflineType(rawType string) bool {
	switch strings.ToLower(strings.TrimSpace(rawType)) {
	case "", "direct", "reject", "reject-drop", "compatible", "pass", "pass-rule", "dns", "rematch":
		return true
	default:
		return false
	}
}

func canonicalGroupType(rawType string) string {
	switch strings.ToLower(strings.TrimSpace(rawType)) {
	case "select":
		return "Selector"
	case "url-test":
		return "URLTest"
	case "fallback":
		return "Fallback"
	case "load-balance":
		return "LoadBalance"
	case "relay":
		return "Relay"
	default:
		return "Unknown"
	}
}

func canonicalProxyType(rawType string) string {
	switch strings.ToLower(strings.TrimSpace(rawType)) {
	case "ss":
		return "Shadowsocks"
	case "ssr":
		return "ShadowsocksR"
	case "snell":
		return "Snell"
	case "socks5":
		return "Socks5"
	case "http":
		return "Http"
	case "vmess":
		return "Vmess"
	case "vless":
		return "Vless"
	case "trojan":
		return "Trojan"
	case "hysteria":
		return "Hysteria"
	case "hysteria2":
		return "Hysteria2"
	case "wireguard":
		return "WireGuard"
	case "tuic":
		return "Tuic"
	case "ssh":
		return "Ssh"
	case "mieru":
		return "Mieru"
	case "anytls":
		return "AnyTLS"
	case "sudoku":
		return "Sudoku"
	case "masque":
		return "Masque"
	case "trusttunnel":
		return "TrustTunnel"
	case "naive":
		return "Naive"
	case "shadowquic":
		return "ShadowQuic"
	case "openvpn":
		return "OpenVPN"
	case "tailscale":
		return "Tailscale"
	case "zerotier":
		return "ZeroTier"
	case "easytier":
		return "EasyTier"
	case "gost-relay":
		return "GostRelay"
	case "direct":
		return "Direct"
	case "reject":
		return "Reject"
	case "reject-drop":
		return "RejectDrop"
	case "compatible":
		return "Compatible"
	case "pass":
		return "Pass"
	case "pass-rule":
		return "PassRule"
	case "rematch":
		return "Rematch"
	case "dns":
		return "Dns"
	default:
		if rawType == "" {
			return "Unknown"
		}
		return rawType
	}
}

func compileRegexList(pattern string) []*regexp2.Regexp {
	if pattern == "" {
		return nil
	}

	parts := strings.Split(pattern, "`")
	result := make([]*regexp2.Regexp, 0, len(parts))
	for _, part := range parts {
		if part == "" {
			continue
		}
		reg, err := regexp2.Compile(part, regexp2.None)
		if err != nil {
			log.Warnln("[Offline] skip invalid regex `%s`: %s", part, err.Error())
			continue
		}
		result = append(result, reg)
	}
	return result
}

func matchAnyRegex(regs []*regexp2.Regexp, value string) bool {
	for _, reg := range regs {
		if matched, _ := reg.MatchString(value); matched {
			return true
		}
	}
	return false
}

func splitNonEmpty(raw, sep string) []string {
	if raw == "" {
		return nil
	}

	parts := strings.Split(raw, sep)
	result := make([]string, 0, len(parts))
	for _, part := range parts {
		trimmed := strings.TrimSpace(part)
		if trimmed != "" {
			result = append(result, trimmed)
		}
	}
	return result
}

func matchExcludeType(excludeTypes []string, rawType, canonicalType string) bool {
	for _, excludeType := range excludeTypes {
		if strings.EqualFold(rawType, excludeType) || strings.EqualFold(canonicalType, excludeType) {
			return true
		}
	}
	return false
}

func cloneProxyMapping(src map[string]any) map[string]any {
	dst := make(map[string]any, len(src))
	for k, v := range src {
		dst[k] = v
	}
	return dst
}

func getOfflineDelay(profilePath, nodeName string) int {
	offlineDelayMu.RLock()
	delay, ok := offlineDelayCache[offlineDelayKey{profilePath: profilePath, nodeName: nodeName}]
	offlineDelayMu.RUnlock()

	if !ok || delay <= 0 {
		return offlineDelayTimeout
	}
	return delay
}

func setOfflineDelay(profilePath, nodeName string, delay int) {
	if delay <= 0 || delay > offlineDelayTimeout {
		delay = offlineDelayTimeout
	}

	offlineDelayMu.Lock()
	offlineDelayCache[offlineDelayKey{profilePath: profilePath, nodeName: nodeName}] = delay
	offlineDelayMu.Unlock()
}
