<!--
	QuickFilter lets people build one query from free text, built-in fields and attributes
	without leaving the keyboard. Every filter is a pill of three parts (field, comparison,
	value), each of which opens its own list. Pills and raw text are two ways to edit that
	same query. Keep the draft local until the user confirms a value.

	Enter takes the highlighted row, and the first match is highlighted, so "service is pay"
	finds payments. Never commit a half-typed value while its suggestions are still loading:
	it would filter on a value that does not exist. Typing alone never turns free text into a
	field filter, because the text row comes first.

	A pill is changed in place and leaves its neighbours alone. Suggest values against the
	other filters, except those on the same field, so that every value it could have is listed.

	Pages supply the schema and suggestion sources. Convert chips to page parameters
	through asQuery before applying them. FilterBar owns restoration and preferences.
	Suggestion modes control lookups only, so a pasted ID still works with lookups off.
-->
<script lang="ts">
	import { tick, untrack, type Snippet } from 'svelte';
	import {
		Check,
		History,
		ListFilter,
		MessageSquareText,
		PencilLine,
		Search,
		Server,
		Signal,
		Tag,
		TriangleAlert,
		Waypoints,
		X
	} from '@lucide/svelte';
	import * as m from '$lib/paraglide/messages';
	import { localeState } from '$lib/state/locale.svelte';
	import FilterMenu from './filter-menu.svelte';
	import {
		canSuggest,
		attributesId,
		suggestionId,
		modeFor,
		type SuggestionModes
	} from './suggestion-mode';
	import {
		type FilterApply,
		type FilterField,
		type FilterOption,
		isFieldSet,
		namedDefault
	} from './fields';
	import {
		type Target,
		type Chip,
		type Schema,
		type Suggestions,
		asQuery,
		chipLabel,
		chipValue,
		chipWord,
		contradictions,
		hasValue,
		lookup,
		normalize,
		textTarget,
		findField,
		fieldExpression,
		same,
		sameChip,
		parseRaw,
		rawQuery,
		unquote
	} from './query';
	import {
		filterOperator,
		type AttributeFilter,
		isExistenceOperator,
		keyOperatorOptions,
		type FilterOperator,
		type OperatorOption
	} from '$lib/utils/attribute-filters';

	type Part = 'field' | 'operator' | 'value';
	type Choice = { id: string; group?: string } & (
		| { kind: 'recent'; chips: Chip[] }
		| { kind: 'text'; value: string; replaces?: string }
		| { kind: 'field'; target: Target }
		| { kind: 'operator'; option: OperatorOption }
		| { kind: 'chip'; chip: Chip }
		| { kind: 'value'; value: string; label: string; typed?: boolean; option?: FilterOption }
	);
	type Props = {
		schema: Schema;
		chips: Chip[];
		applied: FilterApply;
		placeholder: string;
		disabled: boolean;
		description: string;
		onModesChange?: (mode: SuggestionModes) => void;
		run: (next: FilterApply, order: Chip[]) => boolean;
		suggest?: Suggestions;
		suggestionModes: SuggestionModes;
		recent?: Chip[][];
		actions?: Snippet;
		restored: boolean;
	};
	let {
		schema,
		chips,
		applied,
		placeholder,
		disabled,
		description,
		onModesChange,
		run,
		suggest,
		suggestionModes,
		recent = [],
		actions,
		restored
	}: Props = $props();
	const uid = $props.id();
	let root: HTMLDivElement;
	let bar: HTMLDivElement;
	let list = $state<HTMLDivElement>();
	let input = $state<HTMLInputElement | HTMLTextAreaElement>();
	let raw = $state(false);
	let quiet = false;
	let touch = false;
	let opened = $state(false);
	let draft = $state('');
	// The pill being built or edited. While `target` is null the input is free.
	let part = $state<Part>('field');
	let target = $state.raw<Target | null>(null);
	let operator = $state<FilterOperator>('=');
	let editing = $state<number | null>(null);
	// The row reached with the arrow keys. Without one the best match is highlighted.
	let moved = $state<string | null>(null);
	let pointing = false;
	let error = $state('');
	let undo = $state.raw<Chip[] | null>(null);
	let added = $state(-1);
	let queued = $state.raw<(() => void) | null>(null);
	let loading = $state(false);
	let failed = $state(false);
	// Enter was pressed before the suggestions for what is typed arrived.
	let confirming = false;
	let remote = $state.raw<string[]>([]);
	let remoteOf = '';
	let fieldValues = $state.raw<{ key: string; value: string }[]>([]);
	let place = $state({ left: 0, top: 0, width: 0 });

	const fields = $derived(schema.fields);
	const attrs = $derived(schema.attributes);
	const hasFilters = $derived(fields.length > 0 || !!attrs);
	const free = $derived(target === null && editing === null);
	const current = $derived(editing === null ? undefined : chips[editing]);
	const field = $derived(
		target?.kind === 'field' ? fields.find((f) => f.key === target?.key) : undefined
	);
	const multiline = $derived(part === 'value' && field?.kind === 'text' && !!field.multiline);
	const operators = $derived(target ? operatorsOf(target) : []);
	const matchesText = $derived(target?.kind === 'text' || operator.includes('~'));

	function operatorsOf(t: Target): readonly OperatorOption[] {
		if (t.kind === 'attr') return attrs?.operators ?? [];
		return fields.find((f) => t.kind === 'field' && f.key === t.key)?.comparison?.operators ?? [];
	}
	// A page takes one text search and one value of a field without operators.
	const repeats = (t: Target) => t.kind === 'attr' || operatorsOf(t).length > 0;
	const appliedIndex = (t: Target) => (repeats(t) ? -1 : chips.findIndex((c) => same(c, t)));
	const chipOf = (t: Target, op: FilterOperator, value: string): Chip => ({
		kind: t.kind,
		key: t.key,
		value: isExistenceOperator(op) ? '' : value,
		...((t.kind === 'attr' || op !== '=') && { op })
	});
	const label = (t: Target) => chipLabel(t, fields, schema.searchLabel);
	const shown = (chip: Chip) => chipValue(chip, fields, options);
	const optionOf = (chip: Chip) => {
		const f = chip.kind === 'field' ? fields.find((f) => f.key === chip.key) : undefined;
		return f?.kind === 'select' ? lookup(options[f.key] ?? f.options, chip.value) : undefined;
	};

	const lookupField = $derived(part === 'value' ? field : undefined);
	const remoteSource = $derived.by(() => {
		if (part === 'operator') return null;
		if (lookupField)
			return lookupField.remote || (lookupField.kind === 'select' && lookupField.loadOptions)
				? suggestionId(lookupField)
				: null;
		const attribute = part === 'field' || target?.kind === 'attr';
		return attribute && attrs && (suggest || attrs.suggest) ? attributesId : null;
	});
	const remoteMode = $derived(remoteSource ? modeFor(suggestionModes, remoteSource) : null);
	const remoteBlocked = $derived(remoteMode !== null && !canSuggest(remoteMode, draft));
	const needsMore = $derived(remoteBlocked && remoteMode === 'search');

	let options = $state<Record<string, FilterOption[]>>({});
	const optionsOpen = $derived(opened && !raw);
	const reachedThreshold = $derived(canSuggest('search', draft));
	// Dashboard option lists load in full. Fetch each at most once while the panel stays open.
	$effect(() => {
		if (!optionsOpen) return;
		const requested: string[] = [];
		let current = true;
		$effect(() => {
			for (const f of fields) {
				if (f.kind !== 'select' || !f.loadOptions || requested.includes(f.key)) continue;
				const mode = modeFor(suggestionModes, suggestionId(f));
				if (mode === 'off' || (mode === 'search' && !reachedThreshold)) continue;
				requested.push(f.key);
				const load = f.loadOptions;
				untrack(load)
					.then((items) => {
						if (current) options[f.key] = items;
					})
					.catch(() => {
						// Keep manual entry and previously loaded options available if a request fails.
					});
			}
		});
		return () => {
			current = false;
		};
	});

	const defaults = $derived(
		fields.filter((f) => !isFieldSet(f, applied.values) && namedDefault(f))
	);
	const clashes = $derived(contradictions(chips, schema));
	const clashing = $derived(new Set(clashes.flat()));
	const recentShown = $derived(
		recent
			.filter(
				(list) =>
					(list.length !== chips.length || !list.every((c) => chips.some((o) => sameChip(c, o)))) &&
					typeof asQuery(list, schema, {}, true) !== 'string'
			)
			.slice(0, 2)
	);

	// An exact match first, then those that start with what is typed.
	function ranked<T>(items: T[], names: (item: T) => string[], q: string): T[] {
		const rank = (item: T) => {
			const all = names(item).map(normalize);
			if (all.includes(q)) return 0;
			if (all.some((n) => n.startsWith(q))) return 1;
			return all.some((n) => n.includes(q)) ? 2 : 3;
		};
		if (!q) return items;
		return items
			.map((item) => ({ item, rank: rank(item) }))
			.filter((r) => r.rank < 3)
			.sort((a, b) => a.rank - b.rank)
			.map((r) => r.item);
	}

	// The comparisons as words, longest first, so "is not" is not read as "is".
	const words = $derived(
		keyOperatorOptions
			.map((o) => ({ op: o.value, word: o.pill }))
			.sort((a, b) => b.word.length - a.word.length)
	);
	const escaped = (text: string) => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
	const phrases = $derived.by(() => {
		const either = (exists: boolean) =>
			words
				.filter((w) => isExistenceOperator(w.op) === exists)
				.map((w) => escaped(w.word))
				.join('|');
		return {
			value: new RegExp(`^\\s*(.+?)\\s+(${either(false)})\\s+(.*)$`, 'is'),
			exists: new RegExp(`^\\s*(.+?)\\s+(${either(true)})\\s*$`, 'i'),
			name: new RegExp(`(\\s+(${either(false)}|${either(true)}).*|\\s*[!=~:?]+)$`, 'is')
		};
	});
	const knownKeys = $derived(
		part === 'field' && attrs ? (remoteSource === attributesId ? remote : (attrs.keys ?? [])) : []
	);
	function attributeNamed(key: string, plain = false): Target | null {
		if (!attrs || !key || /\s/.test(key) || key.includes('://')) return null;
		const known = knownKeys.includes(key) || attrs.keys?.includes(key) || key.includes('.');
		return known || plain || !schema.showSearch ? { kind: 'attr', key } : null;
	}
	function named(key: string): Target | null {
		const f = findField(fields, key);
		return f ? { kind: 'field', key: f.key } : attributeNamed(key.trim());
	}

	const loaded = (f: FilterField) =>
		f.kind === 'select' &&
		(!f.loadOptions || canSuggest(modeFor(suggestionModes, suggestionId(f)), draft));
	const takesAnyValue = $derived(
		field?.kind !== 'select' || !!field.remote || !!field.loadOptions || !!field.searchable
	);
	const suggestsValues = $derived(
		part === 'value' &&
			!multiline &&
			(field?.kind === 'select' ||
				(field?.kind === 'text' && !!field.examples?.length) ||
				(!!remoteSource && remoteMode !== 'off') ||
				!!(target?.kind === 'attr' && attrs?.loadValues))
	);

	const choices = $derived.by((): Choice[] => {
		const q = normalize(draft);
		if (part === 'operator')
			return operators
				.filter((o) => !q || normalize(o.pill).includes(q) || o.value.startsWith(draft.trim()))
				.map((option) => ({ id: option.value, kind: 'operator', option }));
		return (part === 'value' ? valueChoices(q) : fieldChoices(q)).slice(0, 60);
	});

	function fieldChoices(q: string): Choice[] {
		const name = free ? q.replace(phrases.name, '') : q;
		const fieldRows = ranked(
			fields.filter(
				(f) =>
					!f.hideFromSuggestions &&
					// Changing a pill to a field that is set and takes one value would lose one of them.
					(editing === null ||
						same(chips[editing], { kind: 'field', key: f.key }) ||
						appliedIndex({ kind: 'field', key: f.key }) < 0)
			),
			(f) => [f.label, f.key, f.alias ?? ''].filter(Boolean),
			name
		).map((f): Choice => {
			const t: Target = { kind: 'field', key: f.key };
			return {
				id: 'field:' + f.key,
				kind: 'field',
				target: t,
				group: m.shell_filter_group_fields()
			};
		});
		const keys = ranked([...knownKeys], (key) => [key], name);
		const typedKey = draft.trim().replace(phrases.name, '');
		if (attributeNamed(typedKey, !free) && !keys.includes(typedKey)) keys.push(typedKey);
		const attributeRows = keys.map(
			(key): Choice => ({
				id: 'attr:' + key,
				kind: 'field',
				target: { kind: 'attr', key },
				group: m.shell_filter_group_attributes()
			})
		);
		const rows = [...fieldRows, ...attributeRows];
		if (!free) return rows;
		if (!q)
			return [
				...recentShown.map(
					(list, i): Choice => ({
						id: 'recent:' + i,
						kind: 'recent',
						chips: list,
						group: m.shell_filter_group_recent()
					})
				),
				...rows
			];
		const text: Choice[] = schema.showSearch
			? [
					{
						id: 'text',
						kind: 'text',
						value: draft.trim(),
						replaces: chips.find((c) => c.kind === 'text')?.value
					}
				]
			: [];
		const found: Chip[] = [];
		if (q.length > 1) {
			for (const f of fields) {
				if (f.kind !== 'select' || f.remote || f.hideFromSuggestions || !loaded(f)) continue;
				for (const o of ranked([...(options[f.key] ?? f.options)], (o) => [o.label, o.value], q))
					found.push({ kind: 'field', key: f.key, value: o.value });
			}
			for (const { key, value } of fieldValues)
				if (normalize(value).includes(q)) found.push({ kind: 'field', key, value });
		}
		const values = found
			.filter((c) => !chips.some((o) => sameChip(o, c)))
			.slice(0, 6)
			.map(
				(chip): Choice => ({
					id: 'chip:' + chip.key + '=' + chip.value,
					kind: 'chip',
					chip,
					group: m.shell_filter_group_values()
				})
			);
		const phrase = draft.match(phrases.exists);
		const about = phrase && named(phrase[1]);
		if (about?.kind === 'attr') {
			const op = words.find((w) => normalize(w.word) === normalize(phrase![2]))!.op;
			if (operatorsOf(about).some((o) => o.value === op))
				return [{ id: 'exists', kind: 'chip', chip: chipOf(about, op, '') }, ...text];
		}
		const exact = !!findField(fields, name) || keys.some((key) => normalize(key) === name);
		return exact ? [...rows, ...text, ...values] : [...text, ...values, ...rows];
	}

	function valueChoices(q: string): Choice[] {
		if (!target || multiline || target.kind === 'text' || field?.kind === 'range') return [];
		const plain = (value: string): FilterOption => ({ value, label: value });
		let known: FilterOption[];
		if (field?.kind === 'select' && (!field.remote || remoteMode === 'off'))
			known = [...(options[field.key] ?? field.options)];
		else if (field?.kind === 'text' && field.examples) known = field.examples.map(plain);
		else {
			known = remote.map(plain);
			// The value being changed stays on the list even when the time range no longer has it.
			if (suggestsValues && !q && current && same(current, target) && hasValue(current))
				known = [plain(current.value), ...known.filter((o) => o.value !== current.value)];
		}
		// Levels used to be written "ERROR+".
		const wanted = takesAnyValue ? q : q.replace(/\+$/, '');
		const found = ranked(known, (o) => [o.label, o.value], wanted).map(
			(option): Choice => ({
				id: 'value:' + option.value,
				kind: 'value',
				value: option.value,
				label: option.label,
				option
			})
		);
		const value = unquote(draft);
		if (!q || !takesAnyValue || known.some((o) => o.value === value)) return found;
		const typed: Choice = { id: 'typed', kind: 'value', value, label: draft, typed: true };
		return matchesText ? [typed, ...found] : [...found, typed];
	}

	const active = $derived.by(() => {
		const at = moved === null ? -1 : choices.findIndex((c) => c.id === moved);
		if (at >= 0) return at;
		if (draft.trim()) return choices.length ? 0 : -1;
		if (free) return -1;
		return Math.max(
			0,
			choices.findIndex(
				(c) =>
					(c.kind === 'operator' && c.option.value === operator) ||
					(c.kind === 'field' && !!current && same(c.target, current)) ||
					(c.kind === 'value' && current && target && same(current, target)
						? c.value === current.value
						: false)
			)
		);
	});
	const showPanel = $derived(opened && !raw && (hasFilters || !!draft.trim() || !!target));

	$effect(() => {
		const looksUp = part;
		const t = target;
		const f = lookupField;
		const attr = attrs;
		const lookup = suggest;
		const query = draft.trim();
		const source = JSON.stringify([looksUp, t?.kind, t?.key]);
		// Keep the last answers while the next ones load, so the list does not blink.
		if (source !== remoteOf) {
			remote = [];
			fieldValues = [];
			remoteOf = source;
		}
		failed = false;
		loading = false;
		if (!opened || raw || looksUp === 'operator') return;
		const wanted = looksUp === 'field' ? !!attr : f ? !!f.remote : t?.kind === 'attr';
		const key = looksUp === 'value' && t?.kind === 'attr' ? t.key : '';
		const inSearch =
			looksUp === 'field' && !t && lookup && query.length > 1
				? fields.filter(
						(f) => f.suggestInSearch && canSuggest(modeFor(suggestionModes, suggestionId(f)), query)
					)
				: [];
		const load = (previous: FilterApply, signal: AbortSignal) =>
			lookup
				? lookup(previous, { key, field: f?.key, search: query }, signal)
				: attr?.suggest
					? attr.suggest(previous.attributes, key, query, signal)
					: key && attr?.loadValues
						? attr.loadValues(key)
						: undefined;
		const main =
			wanted && !remoteBlocked && !!(lookup || attr?.suggest || (key && attr?.loadValues));
		if (!main && !inSearch.length) {
			remote = [];
			return;
		}
		const others = chips.filter(
			(c, i) => i !== editing && !(looksUp === 'value' && t && same(c, t) && (c.op ?? '=') === '=')
		);
		const previous = asQuery(others, schema, options, true);
		if (typeof previous === 'string') return;
		const ctrl = new AbortController();
		loading = true;
		const timer = setTimeout(async () => {
			const [own, ...others] = await Promise.allSettled([
				main ? load(previous, ctrl.signal) : undefined,
				...inSearch.map((f) => lookup!(previous, { field: f.key, search: query }, ctrl.signal))
			]);
			if (ctrl.signal.aborted) return;
			if (own.status === 'fulfilled') remote = own.value ?? [];
			else failed = true;
			fieldValues = others.flatMap((r, i) =>
				r.status === 'fulfilled'
					? r.value.slice(0, 3).map((value) => ({ key: inSearch[i].key, value }))
					: []
			);
			loading = false;
			if (confirming) {
				confirming = false;
				await tick();
				submit();
			}
		}, 160);
		return () => {
			clearTimeout(timer);
			ctrl.abort();
		};
	});

	// Filters added from the page, such as a log row, end the chance to undo a clear.
	let emptied = false;
	$effect(() => {
		if (!chips.length) emptied = true;
		else if (emptied) {
			emptied = false;
			undo = null;
		}
	});
	$effect(() => {
		if (disabled || !queued) return;
		const next = queued;
		queued = null;
		untrack(next);
	});

	export function reset() {
		draft = '';
		part = 'field';
		target = null;
		operator = '=';
		editing = null;
		moved = null;
		error = '';
		raw = false;
		opened = false;
		confirming = false;
		queued = null;
	}
	async function focus(select = false, silent = false) {
		await tick();
		quiet = silent;
		input?.focus({ preventScroll: true });
		quiet = false;
		if (select) input?.select();
	}
	function begin() {
		if (!quiet && !raw) opened = true;
	}
	// Move to one part of the pill that is being built or edited.
	function open(next: Part, value = '') {
		part = next;
		draft = value;
		moved = null;
		error = '';
		confirming = false;
		raw = false;
		opened = true;
		// A list is picked from with a finger. The keyboard would only cover it.
		const listed = next === 'value' ? suggestsValues && !value : !free;
		if (touch && listed) input?.blur();
		else void focus(!!value);
	}
	// The value to start from: a list shows the current one highlighted, anything else is edited.
	function startValue(chip: Chip) {
		return suggestsValues && !matchesText ? '' : chip.value;
	}
	function edit(index: number, next: Part) {
		const chip = chips[index];
		editing = index;
		target = { kind: chip.kind, key: chip.key };
		operator = chip.op ?? '=';
		part = next;
		draft = '';
		open(next, next === 'value' ? startValue(chip) : '');
	}
	function choose(t: Target, op: FilterOperator = '=', value = '') {
		const index = editing ?? appliedIndex(t);
		if (editing === null && index >= 0) editing = index;
		target = { kind: t.kind, key: t.key };
		operator = op;
		part = 'value';
		draft = value;
		open('value', value);
	}
	export function openAttribute(seed: AttributeFilter) {
		if (!attrs) return;
		const op = filterOperator(seed);
		const index = chips.findIndex((c) =>
			sameChip(c, { kind: 'attr', key: seed.key, op, value: seed.value })
		);
		reset();
		if (index >= 0) editing = index;
		choose({ kind: 'attr', key: seed.key }, op, seed.value);
		void tick().then(() => input?.scrollIntoView?.({ block: 'nearest' }));
	}

	type ApplyOptions = { literal?: boolean; added?: number; undo?: Chip[] };
	function apply(next: Chip[], how: ApplyOptions = {}) {
		// The page is still answering the last search. Keep this change until it has.
		if (disabled) {
			queued = () => apply(next, how);
			opened = false;
			return;
		}
		const result = asQuery(next, schema, options, how.literal);
		if (typeof result === 'string') {
			error = result;
			return;
		}
		if (!run(result, next)) return;
		added = how.added ?? -1;
		undo = how.undo ?? null;
		reset();
		if (touch) input?.blur();
		else void focus(false, true);
	}
	function remove(index: number) {
		apply(
			chips.filter((_, i) => i !== index),
			{ literal: true }
		);
	}
	function put(chip: Chip, literal = false) {
		const applied = appliedIndex(chip);
		const index = editing ?? (applied < 0 ? null : applied);
		if (index === null) {
			apply([...chips, chip], { literal, added: chips.length });
		} else if (sameChip(chips[index], chip)) {
			cancel();
		} else {
			apply(
				chips.map((c, i) => (i === index ? chip : c)),
				{ literal }
			);
		}
	}
	function commit(t: Target, op: FilterOperator, value: string, literal = false) {
		let v = value;
		if (t.kind === 'field') {
			const f = fields.find((f) => f.key === t.key);
			if (f?.kind === 'select') v = lookup(options[t.key] ?? f.options, value)?.value ?? value;
			if (!v) {
				error = m.shell_filter_attr_error_empty_value();
				return;
			}
		} else if (t.kind === 'text') {
			v = v.trim();
			if (!v) {
				error = m.shell_filter_attr_error_empty_value();
				return;
			}
		}
		put(chipOf(t, op, v), literal);
	}
	function cancel() {
		reset();
		if (touch) input?.blur();
		else void focus(false, true);
	}
	function pickField(t: Target) {
		if (current && same(current, t)) return cancel();
		const op = operatorsOf(t).some((o) => o.value === operator) ? operator : '=';
		if (isExistenceOperator(op)) put(chipOf(t, op, ''));
		else choose(t, op);
	}
	function pickOperator(op: FilterOperator) {
		if (!target) return;
		if (isExistenceOperator(op)) return put(chipOf(target, op, ''));
		// Only the comparison changes: keep the value and apply at once.
		if (current && same(current, target) && hasValue(current))
			return put(chipOf(target, op, current.value), true);
		operator = op;
		open('value');
	}
	function pick(c: Choice) {
		if (c.kind === 'recent') apply(c.chips, { literal: true });
		else if (c.kind === 'text') commit(textTarget, '=', c.value);
		else if (c.kind === 'field') pickField(c.target);
		else if (c.kind === 'operator') pickOperator(c.option.value);
		else if (c.kind === 'chip') put(c.chip, true);
		// A suggested value comes from the data, where a trailing space counts.
		else if (target) commit(target, operator, c.value, !c.typed);
	}
	// One row is highlighted, whether the mouse or the keyboard got there.
	function point(e: PointerEvent, c: Choice) {
		if (e.pointerType === 'touch' || choices[active]?.id === c.id) return;
		pointing = true;
		moved = c.id;
	}
	function submit() {
		if (raw) {
			const next = parseRaw(draft, schema);
			if (typeof next === 'string') error = next;
			else apply(next);
			return;
		}
		// The typed comparison does not suit the field. Searching for it as text would hide that.
		if (free && error) return;
		if (loading && part === 'value' && draft.trim() && !matchesText && moved === null) {
			confirming = true;
			return;
		}
		const choice = opened ? choices[active] : undefined;
		if (choice) pick(choice);
		else if (target && part === 'value') {
			// A pill's own value is literal: quotes in it are part of the value.
			const kept = draft === current?.value;
			if (!takesAnyValue) error = m.shell_filter_invalid();
			else commit(target, operator, kept ? draft : unquote(draft), kept);
		} else if (target) return;
		else if (!draft.trim()) apply(chips, { literal: true });
		else if (schema.showSearch) commit(textTarget, '=', draft);
		else error = m.shell_filter_manual();
	}
	function editRaw() {
		reset();
		raw = true;
		draft = rawQuery(chips);
		void focus();
	}
	function change(value: string) {
		draft = value;
		moved = null;
		error = '';
		confirming = false;
		queued = null;
		if (raw) return;
		opened = true;
		if (part === 'value') readOperator(value);
		else if (free) readField(value);
	}
	// A comparison typed in front of the value: "!=payments", or "not payments" after "is".
	function readOperator(value: string) {
		if (!operators.length) return;
		const symbol = value.match(/^(!~=|!=|~=|!\?=|\?=|=)/)?.[0];
		const typed = operators.find((o) => o.value === symbol && !isExistenceOperator(o.value));
		if (typed) {
			operator = typed.value;
			draft = value.slice(typed.value.length);
			return;
		}
		const word = words.find((w) => w.op === operator)!.word + ' ';
		const longer = operators.find(
			(o) =>
				o.pill.startsWith(word) &&
				value.toLowerCase().startsWith(o.pill.slice(word.length).toLowerCase() + ' ')
		);
		if (!longer) return;
		operator = longer.value;
		draft = value.slice(longer.pill.length - word.length + 1);
	}
	function readField(value: string) {
		const phrase = value.match(phrases.value);
		if (phrase) {
			const t = named(phrase[1]);
			const op = words.find((w) => normalize(w.word) === normalize(phrase[2]))!.op;
			if (t && (op === '=' || operatorsOf(t).some((o) => o.value === op)))
				return choose(t, op, phrase[3]);
		}
		const pair = fieldExpression(value);
		if (!pair) return;
		const f = findField(fields, pair.key);
		if (f) {
			const t: Target = { kind: 'field', key: f.key };
			if (pair.op !== '=' && !operatorsOf(t).some((o) => o.value === pair.op))
				error = m.shell_filter_invalid();
			else choose(t, pair.op, pair.value.trimStart());
			return;
		}
		const t = value.includes('://') ? null : attributeNamed(pair.key, !pair.colon);
		if (!t || !operatorsOf(t).some((o) => o.value === pair.op)) return;
		if (isExistenceOperator(pair.op)) put(chipOf(t, pair.op, ''));
		else choose(t, pair.op, pair.value.trimStart());
	}
	// A query copied as text becomes pills. Anything else is pasted as typed.
	function paste(e: ClipboardEvent) {
		if (!free || raw || draft) return;
		const pasted = parseRaw(e.clipboardData?.getData('text') ?? '', schema);
		if (typeof pasted === 'string' || !pasted.some((c) => c.kind !== 'text')) return;
		const next = [
			...chips.filter((c) => !pasted.some((p) => sameChip(p, c) || (!repeats(c) && same(p, c)))),
			...pasted
		];
		if (typeof asQuery(next, schema, options) === 'string') return;
		e.preventDefault();
		apply(next);
	}
	function stepBack() {
		if (part === 'value' && target) open(operators.length > 1 ? 'operator' : 'field');
		else if (part === 'operator') open('field');
		else if (editing !== null) return remove(editing);
		else if (chips.length) {
			const last = chips.length - 1;
			edit(last, hasValue(chips[last]) ? 'value' : 'operator');
			return;
		}
		if (part === 'field' && editing === null) {
			target = null;
			operator = '=';
		}
	}
	function keydown(e: KeyboardEvent) {
		if (e.isComposing) return;
		touch = false;
		pointing = false;
		if (
			multiline &&
			((e.key === 'Enter' && e.shiftKey) || e.key === 'ArrowUp' || e.key === 'ArrowDown')
		)
			return;
		if (e.key === 'Escape') {
			if (free && !raw && !opened && !draft) return;
			e.preventDefault();
			if (free && !raw && opened) opened = false;
			else cancel();
			return;
		}
		if (e.key === 'Enter') {
			e.preventDefault();
			submit();
			return;
		}
		if (raw) return;
		if (e.key === 'Tab') {
			opened = false;
			return;
		}
		if (
			(e.key === 'ArrowLeft' || e.key === 'ArrowRight') &&
			part === 'value' &&
			operators.length > 1 &&
			(!draft || e.altKey) &&
			!e.shiftKey &&
			!e.metaKey &&
			!e.ctrlKey
		) {
			e.preventDefault();
			const valued = operators.filter((o) => !isExistenceOperator(o.value));
			const step = e.key === 'ArrowRight' ? 1 : -1;
			const at = valued.findIndex((o) => o.value === operator);
			operator = valued[(at + step + valued.length) % valued.length].value;
			error = '';
			opened = true;
			return;
		}
		if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
			e.preventDefault();
			const step = e.key === 'ArrowDown' ? 1 : -1;
			const from = opened ? active : -1;
			opened = true;
			if (!choices.length) return;
			const next = from < 0 && step < 0 ? choices.length - 1 : from + step;
			moved = choices[(next + choices.length) % choices.length].id;
		} else if (e.key === 'Backspace' && !draft && (!free || chips.length)) {
			e.preventDefault();
			stepBack();
		}
	}
	function outside(e: Event) {
		if (e instanceof PointerEvent) touch = e.pointerType === 'touch';
		if (!(e.target instanceof Element) || e.target.closest('[data-filter-menu]')) return;
		if (root.contains(e.target)) return;
		if (raw) return;
		if (free) opened = false;
		else reset();
	}
	function barClick(e: MouseEvent) {
		if (raw || !(e.target instanceof Element) || e.target.closest('button, input, .pop')) return;
		if (!free) reset();
		void focus();
	}

	const clashText = (group: Chip[]) =>
		m.shell_filter_clash({
			label: label(group[0]),
			values: new Intl.ListFormat(localeState.current, { type: 'conjunction' }).format(
				new Set(group.map(shown))
			)
		});

	// The list opens under the pill it belongs to and stays inside the bar.
	$effect(() => {
		if (!showPanel) return;
		void [part, target, editing, draft, operator, chips, clashes, defaults];
		const measure = () => {
			const anchor = bar.querySelector<HTMLElement>('.pill.on') ?? input;
			if (!anchor) return;
			const room = bar.clientWidth;
			const wide = part === 'operator' ? 210 : free ? 390 : 330;
			const width = room < 560 ? room : Math.min(room, wide);
			place = {
				width,
				left:
					free && !chips.length && !defaults.length
						? 0
						: Math.max(0, Math.min(anchor.offsetLeft - (free ? 5 : 0), room - width)),
				top: anchor.offsetTop + anchor.offsetHeight + (free ? 13 : 8)
			};
		};
		void tick().then(measure);
		if (typeof ResizeObserver === 'undefined') return;
		const watch = new ResizeObserver(measure);
		watch.observe(bar);
		return () => watch.disconnect();
	});
	$effect(() => {
		void choices;
		const at = active;
		if (!list || at < 0 || pointing) return;
		void tick().then(() => {
			const row = list?.querySelector<HTMLElement>('[aria-selected=true]');
			if (!row || !list) return;
			const top = row.offsetTop - list.offsetTop;
			if (at === 0) list.scrollTop = 0;
			else if (top < list.scrollTop) list.scrollTop = top - 6;
			else if (top + row.offsetHeight > list.scrollTop + list.clientHeight)
				list.scrollTop = top + row.offsetHeight - list.clientHeight + 6;
		});
	});

	const icons: Record<string, typeof Search> = {
		minSeverity: Signal,
		level: Signal,
		serviceName: Server,
		service: Server,
		server: Server,
		body: MessageSquareText,
		traceId: Waypoints
	};
	const partLabel = $derived(
		part === 'field'
			? m.shell_filter_field()
			: part === 'operator'
				? m.shell_filter_operator()
				: target
					? label(target)
					: ''
	);
	const freePlaceholder = $derived(
		schema.showSearch && !chips.length
			? hasFilters
				? m.shell_filter_search_or_add({ search: placeholder.replace(/(\.{3}|…)$/, '') })
				: placeholder
			: hasFilters
				? m.shell_filter_add()
				: placeholder
	);
	const pillPlaceholder = $derived.by(() => {
		if (part === 'operator') return operatorWord();
		if (part === 'field') return current ? label(current) : target ? label(target) : '';
		return current && target && same(current, target) && hasValue(current)
			? shown(current)
			: m.shell_filter_attr_value_placeholder();
	});
	function operatorWord() {
		if (!target) return '';
		const value = current && same(current, target) ? current.value : '';
		return chipWord(chipOf(target, operator, value), fields);
	}
	const hint = $derived.by(() => {
		if (part === 'field') {
			if (loading) return m.shell_filter_loading();
			return attrs?.keys || knownKeys.length || draft
				? m.shell_filter_no_field()
				: (attrs?.hint ?? m.shell_filter_manual());
		}
		if (part === 'operator') return m.shell_filter_no_option();
		if (multiline) return m.shell_filter_multiline_hint();
		if (field?.kind === 'range') return m.shell_filter_range_hint();
		if (needsMore) return m.shell_filter_suggestion_prompt();
		if (loading) return m.shell_filter_loading();
		if (failed) return m.shell_filter_suggestions_unavailable();
		if (!takesAnyValue) return m.shell_filter_no_option();
		return field?.hint ?? m.shell_filter_value_prompt();
	});
</script>

<svelte:window onpointerdowncapture={outside} onfocusin={outside} />
{#snippet segments(chip: Chip)}
	{@const option = optionOf(chip)}
	<span class="f">{label(chip)}</span>
	<span class="o" class:neg={chip.op?.startsWith('!')}>{chipWord(chip, fields)}</span>
	{#if hasValue(chip)}
		<span class="v"
			>{#if option?.color}<i class="dot" style:background={option.color}></i>{/if}<span
				class={option?.class}>{shown(chip)}</span
			></span
		>
	{/if}
{/snippet}
{#snippet pillInput()}
	{#if multiline}
		<textarea
			bind:this={input}
			value={draft}
			oninput={(e) => change(e.currentTarget.value)}
			onkeydown={keydown}
			onfocus={begin}
			onclick={begin}
			aria-label={partLabel}
			aria-describedby="{uid}-description"
			placeholder={pillPlaceholder}
			rows={Math.min(4, draft.split('\n').length)}
			wrap="off"
			spellcheck="false"
			autocomplete="off"
			class="edit"
		></textarea>
	{:else}
		<input
			bind:this={input}
			value={draft}
			oninput={(e) => change(e.currentTarget.value)}
			onkeydown={keydown}
			onfocus={begin}
			onclick={begin}
			role="combobox"
			aria-expanded={showPanel}
			aria-controls={uid}
			aria-autocomplete="list"
			aria-activedescendant={showPanel && active >= 0 ? uid + '-' + active : undefined}
			aria-label={partLabel}
			aria-describedby="{uid}-description"
			placeholder={pillPlaceholder}
			spellcheck="false"
			autocomplete="off"
			autocapitalize="off"
			class="edit"
			class:has={!!current || part !== 'value'}
			style:width="calc({Math.max(pillPlaceholder.length, draft.length, part === 'value' ? 5 : 2)}ch
			+ 26px)"
		/>
	{/if}
{/snippet}
{#snippet openPill()}
	<span class="pill on" class:tall={multiline}>
		{#if part === 'field' || !target}
			{@render pillInput()}
		{:else}
			<button type="button" class="f" onclick={() => open('field')}>{label(target)}</button>
		{/if}
		{#if part === 'operator'}
			{@render pillInput()}
		{:else if target && operators.length > 1}
			<button
				type="button"
				class="o"
				class:neg={operator.startsWith('!')}
				onclick={() => open('operator')}>{operatorWord()}</button
			>
		{:else if target}
			<span class="o">{operatorWord()}</span>
		{/if}
		{#if part === 'value'}
			{@render pillInput()}
		{:else if current && hasValue(current)}
			<span class="v"><span>{shown(current)}</span></span>
		{/if}
		<button type="button" class="x" aria-label={m.shell_cancel()} onclick={cancel}><X /></button>
	</span>
{/snippet}
<div class="filters" class:lifted={showPanel} bind:this={root}>
	<div class="layout">
		<span class="sr-only" id="{uid}-description">{description}</span>
		{#if restored}<span class="sr-only" role="status">{m.shell_filter_remembered()}</span>{/if}
		<!-- The input inside takes the keyboard. A click beside it only saves aiming. -->
		<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
		<div class="bar" class:open={showPanel} bind:this={bar} onclick={barClick}>
			<div class="flow">
				{#if raw || (!chips.length && !defaults.length && free)}<Search class="lead" />{/if}
				{#if raw}
					<textarea
						bind:this={input}
						value={draft}
						oninput={(e) => change(e.currentTarget.value.replace(/\n/g, ' '))}
						onkeydown={keydown}
						aria-label={m.shell_filter_raw()}
						aria-describedby="{uid}-description"
						rows="1"
						spellcheck="false"
						autocomplete="off"
						autocapitalize="off"
						class="raw"
					></textarea>
				{:else}
					{#each defaults as f (f.key)}
						{#if target?.key !== f.key}
							<button
								type="button"
								class="pill"
								title={m.shell_filter_default_title()}
								onclick={() => {
									reset();
									choose({ kind: 'field', key: f.key });
								}}
							>
								<span class="f">{f.label}</span>
								<span class="o">{f.operatorWord ?? m.attr_op_equals_pill()}</span>
								<span class="v"><span>{namedDefault(f)}</span></span>
							</button>
						{/if}
					{/each}
					{#each chips as c, i (i)}
						{#if i === editing}
							{@render openPill()}
						{:else}
							{@const option = optionOf(c)}
							{@const word = chipWord(c, fields)}
							{@const several = operatorsOf(c).length > 1}
							<span
								class="pill"
								class:new={i === added}
								class:warn={clashing.has(c)}
								data-filter-pill
								title={[label(c), word, hasValue(c) ? shown(c) : ''].join(' ')}
							>
								<button
									type="button"
									class="f"
									aria-label={m.shell_filter_change_field({ value: label(c) })}
									onclick={() => edit(i, 'field')}>{label(c)}</button
								>
								<button
									type="button"
									class="o"
									class:neg={c.op?.startsWith('!')}
									aria-label={m.shell_filter_change_operator({ value: word })}
									onclick={() => edit(i, several ? 'operator' : 'value')}>{word}</button
								>
								{#if hasValue(c)}
									<button
										type="button"
										class="v"
										aria-label={m.shell_filter_change_value({ value: shown(c) })}
										onclick={() => edit(i, 'value')}
										>{#if option?.color}<i class="dot" style:background={option.color}
											></i>{/if}<span class={option?.class}>{shown(c)}</span></button
									>
								{/if}
								<button
									type="button"
									class="x"
									aria-label={c.kind === 'attr'
										? m.shell_filter_remove_aria({ key: c.key })
										: m.shell_filter_remove_field_aria({ label: label(c) })}
									onclick={() => remove(i)}><X /></button
								>
							</span>
						{/if}
					{/each}
					{#if free}
						<input
							bind:this={input}
							value={draft}
							oninput={(e) => change(e.currentTarget.value)}
							onkeydown={keydown}
							onpaste={paste}
							onfocus={begin}
							onclick={begin}
							role="combobox"
							aria-expanded={showPanel}
							aria-controls={uid}
							aria-autocomplete="list"
							aria-activedescendant={showPanel && active >= 0 ? uid + '-' + active : undefined}
							aria-label={freePlaceholder}
							aria-describedby="{uid}-description"
							placeholder={freePlaceholder}
							spellcheck="false"
							autocomplete="off"
							autocapitalize="off"
							class="free"
						/>
					{:else if editing === null}
						{@render openPill()}
					{/if}
				{/if}
			</div>
			{#if showPanel}
				<!-- Keep the focus in the input while a row is clicked. -->
				<!-- svelte-ignore a11y_no_static_element_interactions -->
				<div
					class="pop"
					style:left="{place.left}px"
					style:top="{place.top}px"
					style:width={place.width ? place.width + 'px' : '100%'}
					onmousedown={(e) => e.preventDefault()}
				>
					<div
						role="listbox"
						id={uid}
						aria-label={m.shell_filter_suggestions_aria()}
						class="list"
						class:none={!choices.length}
						bind:this={list}
					>
						{#each choices as c, i (c.id)}
							{#if c.group && c.group !== choices[i - 1]?.group}
								<div class="group" role="presentation">{c.group}</div>
							{/if}
							<button
								type="button"
								id={uid + '-' + i}
								role="option"
								aria-selected={i === active}
								tabindex="-1"
								class="row"
								onpointermove={(e) => point(e, c)}
								onclick={() => pick(c)}
							>
								{#if c.kind === 'recent'}
									<History /><span class="minis"
										>{#each c.chips as chip, n (n)}<span class="pill">{@render segments(chip)}</span
											>{/each}</span
									>
								{:else if c.kind === 'text'}
									<Search /><span
										><em>{label(textTarget)} {m.attr_op_contains_pill()}</em>
										{c.value}</span
									>
									{#if c.replaces && c.replaces !== c.value}<small
											>{m.shell_filter_replaces({ value: c.replaces })}</small
										>{/if}
								{:else if c.kind === 'field'}
									{@const Icon =
										c.target.kind === 'attr' ? Tag : (icons[c.target.key] ?? ListFilter)}
									<Icon /><span>{label(c.target)}</span>
								{:else if c.kind === 'operator'}
									<span class:neg={c.option.value.startsWith('!')}>{c.option.pill}</span>
									<small class="code">{c.option.value}</small>
								{:else if c.kind === 'chip'}
									<span class="pill">{@render segments(c.chip)}</span>
								{:else}
									{@const kept = current?.value === c.value && !c.typed}
									{#if c.typed}<PencilLine />{:else if c.option?.color}<i
											class="dot"
											style:background={c.option.color}
										></i>{:else if kept}<Check />{:else}<Tag />{/if}
									{#if c.typed}
										<span
											>{matchesText
												? m.shell_filter_text_value({ value: c.label })
												: m.shell_filter_exact({ value: c.label })}</span
										>
									{:else}
										<span class={c.option?.class}>{c.label || '""'}</span>
									{/if}
								{/if}
							</button>
						{/each}
					</div>
					{#if !choices.length}
						<p class="say">{hint}</p>
					{:else if needsMore || failed}
						<p class="say more">{hint}</p>
					{/if}
					{#if choices.length}
						<div class="foot" aria-hidden="true">
							<span><kbd>↑↓</kbd>{m.shell_filter_key_move()}</span>
							<span><kbd>↵</kbd>{m.shell_filter_key_choose()}</span>
							{#if part === 'value' && operators.length > 1}
								<span><kbd>←→</kbd>{m.shell_filter_key_compare()}</span>
							{:else if part !== 'operator'}
								<span><kbd>Esc</kbd>{m.shell_filter_key_close()}</span>
							{/if}
						</div>
					{/if}
				</div>
			{/if}
		</div>
		<div class="tools">
			{#if raw}
				<button type="button" class="apply" onclick={submit}>{m.shell_apply()}</button>
			{:else}
				{#if chips.length}
					<button type="button" class="tool" onclick={() => apply([], { undo: [...chips] })}
						>{m.shell_filter_clear_all()}</button
					>
				{:else if undo}
					<button type="button" class="tool" onclick={() => apply(undo!, { literal: true })}
						>{m.shell_filter_undo()}</button
					>
				{/if}
				{#if hasFilters}
					<FilterMenu
						query={rawQuery(chips)}
						{restored}
						modes={suggestionModes}
						{fields}
						hasAttributes={!!(attrs && (suggest || attrs.suggest))}
						{onModesChange}
						onOpen={() => (opened = false)}
						onEditRaw={editRaw}
					/>
				{/if}
			{/if}
		</div>
		<div class="actions">{@render actions?.()}</div>
		{#if error}<div role="alert" class="error">{error}</div>{/if}
		{#each clashes as group (group[0].kind + group[0].key)}
			<div class="clash" role="status"><TriangleAlert /><span>{clashText(group)}</span></div>
		{/each}
	</div>
</div>

<style>
	.filters {
		--fb-surface: var(--background);
		--fb-pill: #eef0f6;
		--fb-pill-hover: #dfe3f0;
		--fb-row: #eef2fe;
		--fb-foot: #f3f4f9;
		--fb-quiet: #5c6078;
		--fb-edge: #14172a29;
		--fb-ring: var(--primary);
		--fb-not: #c2310f;
		--fb-warn: #855400;
		--fb-shadow: 0 1px 2px #14172a0f, 0 14px 40px -8px #14172a33;
		position: relative;
		container-type: inline-size;
	}
	:global(.dark) .filters {
		--fb-surface: var(--card);
		--fb-pill: #2b2d35;
		--fb-pill-hover: #3a3d48;
		--fb-row: #31333c;
		--fb-foot: #1f2026;
		--fb-quiet: #9a9ca8;
		--fb-edge: #ffffff21;
		--fb-ring: var(--cobalt-bright);
		--fb-not: #ff8767;
		--fb-warn: #f3c546;
		--fb-shadow: 0 1px 2px #0005, 0 14px 40px -8px #000c;
	}
	.lifted {
		z-index: 30;
	}
	.layout {
		display: grid;
		grid-template-columns: minmax(0, 1fr) auto;
		row-gap: 8px;
		align-items: start;
	}
	button {
		cursor: pointer;
	}
	.bar {
		grid-area: 1 / 1;
		position: relative;
		min-width: 0;
		min-height: 42px;
		padding: 6px 112px 6px 6px;
		border-radius: 11px;
		background: var(--fb-surface);
		box-shadow: 0 0 0 1px var(--fb-edge);
		transition: box-shadow 0.12s;
		cursor: text;
	}
	.bar:focus-within,
	.bar.open {
		box-shadow:
			0 0 0 1.5px var(--fb-ring),
			0 0 0 5px color-mix(in srgb, var(--fb-ring) 16%, transparent);
	}
	.flow {
		display: flex;
		flex-wrap: wrap;
		align-items: center;
		gap: 6px;
		min-height: 30px;
	}
	.flow > :global(.lead) {
		width: 16px;
		height: 16px;
		flex: none;
		margin-left: 8px;
		color: var(--fb-quiet);
	}
	.pill {
		display: inline-flex;
		gap: 1px;
		height: 30px;
		min-width: 0;
		max-width: 100%;
		border-radius: 8px;
		overflow: hidden;
		font-size: 13.5px;
	}
	.pill > * {
		display: flex;
		align-items: center;
		flex: none;
		min-width: 0;
		height: 100%;
		padding: 0 9px;
		background: var(--fb-pill);
		color: var(--fb-quiet);
		white-space: nowrap;
	}
	.pill > button:hover,
	button.pill:hover > * {
		background: var(--fb-pill-hover);
	}
	.pill > :focus-visible {
		outline: 2px solid var(--fb-ring);
		outline-offset: -2px;
	}
	.pill .f {
		display: block;
		max-width: 55cqw;
		flex: 0 1 auto;
		min-width: 40px;
		overflow: hidden;
		text-overflow: ellipsis;
		font-weight: 500;
		line-height: 30px;
	}
	.neg,
	.pill .neg {
		color: var(--fb-not);
	}
	.pill .v {
		/* A long value is cut before the field's name is. */
		flex: 0 1000000 auto;
		gap: 6px;
		min-width: 60px;
		justify-content: center;
		color: var(--foreground);
		font-weight: 600;
	}
	.v > span {
		overflow: hidden;
		text-overflow: ellipsis;
	}
	.pill .x {
		width: 27px;
		padding: 0;
		justify-content: center;
	}
	.pill .x :global(svg) {
		width: 13px;
		height: 13px;
		stroke-width: 2.3;
	}
	.pill .x:hover {
		color: var(--foreground);
	}
	.pill.on {
		box-shadow: 0 0 0 1.5px var(--fb-ring);
	}
	.pill .edit {
		flex: 0 1000000 auto;
		min-width: 60px;
		max-width: 100%;
		border: 0;
		outline: none;
		background: var(--fb-surface);
		color: var(--foreground);
		font-weight: 600;
	}
	.edit::placeholder,
	.free::placeholder {
		color: var(--fb-quiet);
		opacity: 1;
	}
	.edit.has::placeholder {
		color: var(--foreground);
	}
	.pill.tall {
		height: auto;
		min-height: 30px;
	}
	.pill.tall > * {
		height: auto;
	}
	.pill.tall .edit {
		width: min(36ch, 50cqw);
		padding: 5px 9px;
		resize: none;
		font-weight: 500;
	}
	.pill.warn {
		box-shadow: 0 0 0 1.5px var(--fb-warn);
	}
	.pill.new {
		animation: appear 0.2s cubic-bezier(0.2, 0.9, 0.3, 1.25);
	}
	@keyframes appear {
		from {
			opacity: 0;
			transform: scale(0.92);
		}
	}
	.dot {
		width: 8px;
		height: 8px;
		flex: none;
		border-radius: 99px;
	}
	.free,
	.raw {
		flex: 1 1 130px;
		min-width: 0;
		height: 30px;
		padding: 0 8px;
		border: 0;
		outline: none;
		background: none;
		font-size: 14px;
		text-overflow: ellipsis;
	}
	.raw {
		field-sizing: content;
		height: auto;
		min-height: 30px;
		max-height: 8rem;
		padding: 5px 8px;
		resize: none;
		font-family: var(--font-code);
		font-size: 13px;
		font-variant-ligatures: none;
	}
	.tools {
		grid-area: 1 / 1;
		justify-self: end;
		display: flex;
		align-items: center;
		gap: 2px;
		position: relative;
		margin: 3px 4px 0 0;
	}
	.tools .tool,
	.tools :global(.menu-trigger) {
		display: flex;
		align-items: center;
		justify-content: center;
		height: 36px;
		padding: 0 9px;
		border-radius: 8px;
		color: var(--fb-quiet);
		font-size: 14px;
		font-weight: 500;
		white-space: nowrap;
	}
	.tools :global(.menu-trigger) {
		width: 36px;
		padding: 0;
	}
	.tools .tool:hover,
	.tools :global(.menu-trigger:hover),
	.tools :global(.menu-trigger[data-state='open']) {
		background: var(--fb-pill);
		color: var(--foreground);
	}
	.apply {
		height: 36px;
		padding: 0 14px;
		border-radius: 8px;
		background: var(--primary);
		color: var(--primary-foreground);
		font-size: 14px;
		font-weight: 600;
	}
	.actions {
		grid-area: 1 / 2;
		display: flex;
		flex-wrap: wrap;
		align-items: center;
		gap: 8px;
		min-height: 42px;
		margin-left: 8px;
	}
	.actions:empty {
		display: none;
	}
	.pop {
		position: absolute;
		z-index: 1;
		overflow: hidden;
		border-radius: 12px;
		background: var(--popover);
		box-shadow:
			0 0 0 1px var(--fb-edge),
			var(--fb-shadow);
		color: var(--popover-foreground);
		cursor: default;
		animation: drop 0.13s ease-out;
	}
	@keyframes drop {
		from {
			opacity: 0;
			transform: translateY(-4px);
		}
	}
	.list {
		max-height: min(334px, 50dvh);
		padding: 5px;
		overflow-y: auto;
		overscroll-behavior: contain;
	}
	.list.none {
		display: none;
	}
	.group {
		padding: 8px 9px 5px;
		color: var(--fb-quiet);
		font-size: 13px;
		font-weight: 500;
	}
	.row {
		display: flex;
		align-items: center;
		gap: 10px;
		width: 100%;
		min-height: 35px;
		padding: 5px 9px;
		border-radius: 8px;
		font-size: 14px;
		text-align: left;
	}
	.row > :global(svg) {
		width: 16px;
		height: 16px;
		flex: none;
		color: var(--fb-quiet);
	}
	.row > span {
		min-width: 0;
		overflow: hidden;
		text-overflow: ellipsis;
		white-space: nowrap;
	}
	.row em {
		color: var(--fb-quiet);
		font-style: normal;
	}
	.row small {
		flex: 0 100 auto;
		min-width: 0;
		margin-left: auto;
		overflow: hidden;
		color: var(--fb-quiet);
		font-size: 13px;
		text-overflow: ellipsis;
		white-space: nowrap;
	}
	.row .code {
		font-family: var(--font-code);
		font-variant-ligatures: none;
	}
	.row[aria-selected='true'] {
		background: var(--fb-row);
	}
	.row .pill {
		height: 25px;
		font-size: 13px;
	}
	.row .pill > * {
		padding: 0 7px;
	}
	.row .pill .f {
		line-height: 25px;
	}
	.row[aria-selected='true'] .pill > * {
		background: var(--fb-pill-hover);
	}
	.row > .minis {
		display: flex;
		flex: 1;
		gap: 5px;
		mask: linear-gradient(90deg, #000 88%, #0000);
	}
	.minis .pill,
	.minis .pill > * {
		flex: none;
		max-width: none;
	}
	.say {
		padding: 13px 14px;
		color: var(--fb-quiet);
		font-size: 14px;
	}
	.say.more {
		padding-top: 6px;
	}
	.foot {
		display: flex;
		align-items: center;
		gap: 12px;
		min-height: 40px;
		padding: 5px 13px;
		border-top: 1px solid var(--border);
		background: var(--fb-foot);
		color: var(--fb-quiet);
		font-size: 13px;
		white-space: nowrap;
	}
	kbd {
		margin-right: 5px;
		padding: 1px 6px;
		border-radius: 5px;
		background: var(--fb-pill);
		font-family: var(--font-code);
		font-size: 12px;
		font-weight: 500;
	}
	.error,
	.clash {
		grid-column: 1 / -1;
	}
	.error {
		color: var(--fb-not);
		font-size: 13px;
	}
	.clash {
		display: flex;
		align-items: center;
		gap: 10px;
		padding: 10px 13px;
		border-radius: 11px;
		background: color-mix(in srgb, var(--fb-warn) 12%, transparent);
		font-size: 14px;
	}
	.clash > :global(svg) {
		width: 16px;
		height: 16px;
		flex: none;
		color: var(--fb-warn);
	}
	@container (max-width: 620px) {
		.bar {
			grid-area: 1 / 1 / 2 / 3;
			padding: 7px;
		}
		.flow {
			gap: 7px;
		}
		.flow > :global(.lead) {
			margin-left: 6px;
		}
		.flow .pill {
			height: 36px;
			border-radius: 9px;
			font-size: 14.5px;
		}
		.flow .pill > * {
			padding: 0 10px;
		}
		.flow .pill .f {
			line-height: 36px;
		}
		.flow .pill .x {
			width: 36px;
			padding: 0;
		}
		.flow .pill .x :global(svg) {
			width: 15px;
			height: 15px;
		}
		.flow .pill.tall {
			height: auto;
		}
		.free,
		.raw {
			height: 36px;
			padding: 0 6px;
		}
		.raw {
			height: auto;
			padding: 6px;
		}
		.tools {
			grid-area: 2 / 2;
			margin: 0;
		}
		.tools .tool,
		.tools :global(.menu-trigger),
		.apply {
			height: 44px;
		}
		.tools :global(.menu-trigger) {
			width: 44px;
		}
		.actions {
			grid-area: 2 / 1;
			min-height: 44px;
			margin: 0;
		}
		.list {
			max-height: min(320px, 45dvh);
		}
		.row {
			min-height: 44px;
			font-size: 15px;
		}
		.foot {
			display: none;
		}
	}
	/* iOS zooms the page into a focused input whose text is under 16px. */
	@media (max-width: 767px), (pointer: coarse) {
		.free,
		.raw,
		.pill .edit {
			font-size: 16px;
		}
	}
	@media (prefers-reduced-motion: reduce) {
		.pill.new,
		.pop {
			animation: none;
		}
		.bar {
			transition: none;
		}
	}
</style>
