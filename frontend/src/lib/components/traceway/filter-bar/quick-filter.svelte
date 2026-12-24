<!--
	QuickFilter lets people build one query from free text, built-in fields and attributes
	without leaving the keyboard. Chips and raw text are two ways to edit that same query.
	Keep the draft local until the user confirms a value or submits the full expression.
	A matching suggestion alone must never turn free text into a field filter.

	Order carries meaning. When editing a chip, scope suggestions to the chips on its left.
	Changing its value or operator invalidates the filters to its right. Removing a chip
	only relaxes the query, so keep its neighbours. Cancelling or confirming an unchanged
	value must leave the entire applied query intact.

	Pages supply the schema and suggestion sources. Convert chips to page parameters
	through asQuery before applying them. FilterBar owns restoration and preferences.
	Suggestion modes control lookups only, so a pasted ID still works with lookups off.
	Changing the operator should preserve the current options and keyboard selection.
-->
<script lang="ts">
	import { tick, untrack, type Snippet } from 'svelte';
	import {
		Search,
		X,
		ChevronRight,
		Tag,
		TextCursorInput,
		ListFilter,
		ArrowRight,
		History
	} from '@lucide/svelte';
	import * as m from '$lib/paraglide/messages';
	import SuggestionSettings from './suggestion-settings.svelte';
	import {
		canSuggest,
		attributesId,
		suggestionId,
		modeFor,
		type SuggestionModes
	} from './suggestion-mode';
	import { type FilterApply, type FilterOption, isFieldSet, namedDefault } from './fields';
	import {
		type Target,
		type Chip,
		type Schema,
		type Suggestions,
		asQuery,
		chipLabel,
		chipValue,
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
		operatorOption,
		type FilterOperator
	} from '$lib/utils/attribute-filters';

	type Choice = { target: Target; value?: string; name: string; label?: string; info?: string };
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
		actions,
		restored
	}: Props = $props();
	const uid = $props.id();
	let root: HTMLDivElement;
	let input = $state<HTMLInputElement | HTMLTextAreaElement>();
	let raw = $state(false);
	let quiet = false;
	let opened = $state(false);
	let draft = $state('');
	let selected = $state<Target | null>(null);
	let editing = $state<number | null>(null);
	let armed = $state(false);
	let active = $state(-1);
	let error = $state('');
	let loading = $state(false);
	let failed = $state(false);
	let remote = $state<string[]>([]);
	const fields = $derived(schema.fields);
	const attrs = $derived(schema.attributes);
	const hasFilters = $derived(fields.length > 0 || !!attrs);
	const prefix = $derived(editing === null ? chips : chips.slice(0, editing));
	const field = $derived(
		selected?.kind === 'field' ? fields.find((f) => f.key === selected?.key) : undefined
	);
	const multiline = $derived(field?.kind === 'text' && field.multiline);
	const remoteQuery = $derived(editing !== null && draft === chips[editing]?.value ? '' : draft);
	const remoteSource = $derived(
		field?.remote || (field?.kind === 'select' && field.loadOptions)
			? suggestionId(field)
			: attrs && (suggest || attrs.suggest) && (!selected || selected.kind === 'attr')
				? attributesId
				: null
	);
	const remoteMode = $derived(remoteSource ? modeFor(suggestionModes, remoteSource) : null);
	const remoteBlocked = $derived(remoteMode !== null && !canSuggest(remoteMode, remoteQuery));
	const needsMore = $derived(remoteBlocked && remoteMode === 'search');

	let options = $state<Record<string, FilterOption[]>>({});
	const optionsOpen = $derived(opened && !raw && !disabled);
	const reachedThreshold = $derived(canSuggest('search', remoteQuery));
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
	const operators = $derived(
		selected?.kind === 'attr' ? attrs?.operators : field?.comparison?.operators
	);
	const exists = $derived(selected?.kind === 'attr' && isExistenceOperator(selected.op ?? '='));
	const defaults = $derived(
		fields.filter((f) => !isFieldSet(f, applied.values) && namedDefault(f))
	);
	const hasSearch = $derived(chips.some((c) => c.kind === 'text'));
	const label = (target: Target) => chipLabel(target, fields);
	const shown = (chip: Chip) => chipValue(chip, fields, options);
	function name(c: Chip) {
		return (
			label(c) +
			' ' +
			(c.op ? operatorOption(c.op).pill : '=') +
			(c.op && isExistenceOperator(c.op) ? '' : ' ' + shown(c))
		);
	}
	function optionChoices(target: Target, opts: readonly FilterOption[], q: string) {
		return opts
			.filter((o) => normalize(o.label).includes(q) || normalize(o.value).includes(q))
			.map((o) => ({
				target,
				name: label(target),
				value: o.value,
				label: o.label,
				info: o.label === o.value ? undefined : o.value
			}));
	}
	const choices = $derived.by(() => {
		const q =
			editing !== null &&
			(draft === chips[editing]?.value || (chips[editing] && draft === shown(chips[editing])))
				? ''
				: normalize(draft);
		const result: Choice[] = [];
		if (!selected) {
			for (const f of fields) {
				const t: Target = { kind: 'field', key: f.key };
				if (f.hideFromSuggestions || chips.some((c) => same(c, t))) continue;
				if (!q || [f.label, f.key, f.alias ?? ''].some((v) => normalize(v).includes(q)))
					result.push({ target: t, name: f.label, info: f.key !== f.label ? f.key : undefined });
				if (
					q &&
					f.kind === 'select' &&
					!f.remote &&
					(!f.loadOptions || canSuggest(modeFor(suggestionModes, suggestionId(f)), remoteQuery))
				)
					result.push(...optionChoices(t, options[f.key] ?? f.options, q).slice(0, 6));
			}
			if (attrs) {
				const keys = attrs.suggest || suggest ? remote : (attrs.keys ?? []);
				for (const key of keys)
					if (normalize(key).includes(q))
						result.push({ target: { kind: 'attr', key, op: '=' }, name: key });
			}
			if (schema.showSearch && !hasSearch && q)
				result.unshift({
					target: textTarget,
					name: m.shell_filter_text(),
					value: draft.trim(),
					label: draft.trim()
				});
		} else if (!exists && !multiline) {
			if (field?.kind === 'select' && !field.remote && (!field.loadOptions || !remoteBlocked)) {
				const known = options[field.key] ?? field.options;
				result.push(...optionChoices(selected, known, q));
				if (field.searchable && q && !lookup(known, draft))
					result.unshift({ target: selected, name: label(selected), value: draft, label: draft });
			} else {
				const values = field?.kind === 'text' && field.examples ? field.examples : remote;
				for (const v of values)
					if (normalize(v).includes(q))
						result.push({ target: selected, name: label(selected), value: v, label: v });
				if (q && draft && !result.some((o) => o.value === draft))
					result.unshift({ target: selected, name: label(selected), value: draft, label: draft });
			}
		}
		return result.slice(0, 60);
	});
	const showPanel = $derived(
		opened && !raw && !armed && !!(attrs || draft || error || selected || choices.length)
	);

	$effect(() => {
		const target = selected;
		const attr = attrs;
		const lookup = suggest;
		const query = remoteQuery;
		const fieldKey = field?.remote ? field.key : undefined;
		const key = target?.kind === 'attr' ? target.key : '';
		remote = [];
		failed = false;
		loading = false;
		active = -1;
		if (
			!opened ||
			remoteBlocked ||
			raw ||
			armed ||
			disabled ||
			(!attr && !fieldKey) ||
			(target && target.kind !== 'attr' && !fieldKey)
		)
			return;
		const previous = asQuery(prefix, schema, options);
		if (typeof previous === 'string') return;
		const ctrl = new AbortController();
		const load = () =>
			lookup
				? lookup(previous, { key, field: fieldKey, search: query }, ctrl.signal)
				: attr?.suggest
					? attr.suggest(previous.attributes, key, query, ctrl.signal)
					: attr?.loadValues?.(key);
		if (!lookup && !attr?.suggest && (!key || !attr?.loadValues)) return;
		loading = true;
		const timer = setTimeout(async () => {
			try {
				const values = await load();
				if (!ctrl.signal.aborted) remote = values ?? [];
			} catch {
				if (!ctrl.signal.aborted) failed = true;
			} finally {
				if (!ctrl.signal.aborted) loading = false;
			}
		}, 160);
		return () => {
			clearTimeout(timer);
			ctrl.abort();
		};
	});

	export function reset(keepOpen = false) {
		draft = '';
		selected = null;
		editing = null;
		armed = false;
		active = -1;
		error = '';
		raw = false;
		opened = keepOpen;
	}
	async function focus(select = false, silent = false) {
		await tick();
		quiet = silent;
		input?.focus({ preventScroll: true });
		quiet = false;
		if (select) input?.select();
	}
	function begin() {
		if (quiet) return;
		opened = true;
	}
	function choose(t: Target, index: number | null = null, value = '') {
		selected = { ...t };
		editing = index;
		draft = value;
		armed = false;
		active = -1;
		error = '';
		begin();
		void focus(index !== null);
	}
	export function openAttribute(seed: AttributeFilter) {
		if (!attrs) return;
		raw = false;
		const target = { kind: 'attr' as const, key: seed.key, op: filterOperator(seed) };
		const index = chips.findIndex((c) => sameChip(c, { ...target, value: seed.value }));
		choose(target, index < 0 ? null : index, seed.value);
		void tick().then(() => input?.scrollIntoView?.({ block: 'nearest' }));
	}
	function edit(c: Chip, index: number) {
		raw = false;
		choose(
			{ kind: c.kind, key: c.key, op: c.op },
			index,
			fields.some((f) => f.key === c.key && c.kind === 'field' && f.kind === 'select')
				? shown(c)
				: c.value
		);
	}
	function apply(next: Chip[], keepOpen = false, literal = false) {
		if (disabled) return;
		const result = asQuery(next, schema, options, literal);
		if (typeof result === 'string') {
			error = result;
			opened = true;
			return;
		}
		if (run(result, next)) {
			reset(keepOpen);
			void focus(false, true);
		}
	}
	function remove(index: number) {
		apply(chips.filter((_, i) => i !== index));
	}
	function commit(t: Target, value: string, literal = false) {
		let v = value;
		if (t.kind === 'field') {
			const f = fields.find((f) => f.key === t.key);
			if (f?.kind === 'select') {
				const option = lookup(options[t.key] ?? f.options, value);
				if (
					!option &&
					!f.remote &&
					!f.loadOptions &&
					!f.searchable &&
					!(editing !== null && value === chips[editing]?.value)
				) {
					error = m.shell_filter_invalid();
					return;
				}
				v = option?.value ?? value;
			}
			if (!v && (f?.kind !== 'select' || f.remote || f.loadOptions || f.searchable)) {
				error = m.shell_filter_attr_error_empty_value();
				return;
			}
		}
		if (t.kind === 'text') {
			if (editing === null && hasSearch) {
				error = m.shell_filter_duplicate_text();
				return;
			}
			if (!v.trim()) {
				error = m.shell_filter_attr_error_empty_value();
				return;
			}
			v = v.trim();
		}
		const chip = { ...t, value: t.op && isExistenceOperator(t.op) ? '' : v };
		if (editing !== null && chips[editing] && sameChip(chips[editing], chip)) {
			reset(true);
			void focus(false, true);
			return;
		}
		apply([...prefix, chip], true, literal);
	}
	function pick(o: Choice) {
		if (o.value === undefined) choose(o.target);
		// A suggested value comes from the data, where a trailing space counts.
		else commit(o.target, o.value, o.value !== draft);
	}
	function submit() {
		if (disabled) return;
		if (raw) {
			const next = parseRaw(draft, schema);
			if (typeof next === 'string') {
				error = next;
				return;
			}
			apply(next);
			return;
		}
		if (!selected && error) return;
		if (opened && active >= 0 && choices[active]) {
			pick(choices[active]);
			return;
		}
		if (selected) {
			// A chip's own value is literal: quotes in it are part of the value.
			const kept = editing !== null && draft === chips[editing]?.value;
			commit(selected, kept ? draft : unquote(draft));
			return;
		}
		if (!draft.trim()) {
			apply(chips);
			return;
		}
		if (schema.showSearch) commit(textTarget, draft);
		else error = m.shell_filter_manual();
	}
	function toggleRaw() {
		if (raw) {
			submit();
			return;
		}
		reset();
		raw = true;
		draft = rawQuery(chips);
		void focus();
	}
	function setOperator(op: FilterOperator) {
		if (!selected || !operators?.some((o) => o.value === op)) return;
		// Keep the field, suggestions and keyboard selection stable when only the comparison changes.
		selected.op = selected.kind === 'field' && op === '=' ? undefined : op;
		if (isExistenceOperator(op)) active = -1;
		error = '';
	}
	function change(value: string) {
		draft = value;
		active = -1;
		error = '';
		armed = false;
		begin();
		if (raw) return;
		if (selected) {
			const prefix = value.match(/^(!~=|!=|~=|!\?=|\?=|=)/)?.[0];
			const op = operators?.find((o) => o.value === prefix);
			if (op) {
				setOperator(op.value);
				draft = value.slice(op.value.length);
			}
			return;
		}
		const pair = fieldExpression(value);
		if (!pair) return;
		const { key, op } = pair;
		const f = findField(fields, key);
		if (f) {
			if (op !== '=' && !f.comparison?.operators.some((o) => o.value === op)) {
				error = m.shell_filter_invalid();
				return;
			}
			const i = chips.findIndex((c) => c.kind === 'field' && c.key === f.key);
			choose(
				{ kind: 'field', key: f.key, op: op === '=' ? undefined : op },
				i < 0 ? null : i,
				pair.value
			);
		} else if (
			attrs &&
			key &&
			!/\s/.test(key) &&
			(!pair.colon ||
				!schema.showSearch ||
				key.includes('.') ||
				remote.includes(key) ||
				attrs.keys?.includes(key)) &&
			!value.includes('://') &&
			attrs.operators.some((o) => o.value === op)
		) {
			choose({ kind: 'attr', key, op }, null, pair.value);
		}
	}
	function keydown(e: KeyboardEvent) {
		if (e.isComposing) return;
		if (
			multiline &&
			((e.key === 'Enter' && e.shiftKey) || e.key === 'ArrowUp' || e.key === 'ArrowDown')
		)
			return;
		if (e.key === 'Escape') {
			e.preventDefault();
			reset();
			void focus(false, true);
			return;
		}
		if (e.key === 'Enter') {
			e.preventDefault();
			submit();
			return;
		}
		if (raw) return;
		if (
			selected &&
			operators &&
			operators.length > 1 &&
			(!draft || e.altKey) &&
			!armed &&
			!e.shiftKey &&
			!e.metaKey &&
			!e.ctrlKey &&
			(e.key === 'ArrowLeft' || e.key === 'ArrowRight')
		) {
			e.preventDefault();
			const index = operators.findIndex((o) => o.value === (selected?.op ?? '='));
			const step = e.key === 'ArrowRight' ? 1 : -1;
			setOperator(operators[(index + step + operators.length) % operators.length].value);
			begin();
			return;
		}
		if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
			e.preventDefault();
			begin();
			if (choices.length) {
				active =
					e.key === 'ArrowDown'
						? (active + 1) % choices.length
						: active <= 0
							? choices.length - 1
							: active - 1;
				void tick().then(() =>
					document.getElementById(uid + '-' + active)?.scrollIntoView?.({ block: 'nearest' })
				);
			}
		} else if (e.key === 'Backspace' && !draft) {
			e.preventDefault();
			if (editing !== null) {
				if (armed) remove(editing);
				else armed = true;
			} else if (selected) {
				reset();
				void focus();
			} else if (chips.length) {
				edit(chips[chips.length - 1], chips.length - 1);
				armed = true;
				draft = '';
			}
		}
	}
	function outside(e: Event) {
		if (e.target instanceof Element && e.target.closest('[data-suggestion-settings]')) return;
		if (root && !root.contains(e.target as Node)) {
			opened = false;
			active = -1;
			if (editing !== null || armed) reset();
		}
	}
</script>

<svelte:window onpointerdown={outside} onfocusin={outside} />
{#snippet rawEditor()}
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
		class="raw min-w-0 grow resize-none bg-transparent text-base outline-none md:text-sm"
	></textarea>
{/snippet}
{#snippet editor()}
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
		aria-label={selected ? label(selected) : placeholder}
		aria-describedby="{uid}-description"
		placeholder={armed
			? ''
			: selected
				? exists
					? '↵'
					: m.shell_filter_attr_value_placeholder()
				: schema.showSearch
					? placeholder
					: attrs
						? m.shell_filter_manual()
						: m.shell_filter_pick()}
		spellcheck="false"
		autocomplete="off"
		class="min-w-0 bg-transparent text-base outline-none placeholder:text-muted-foreground md:text-sm"
		class:in-chip={!!selected}
		class:grow={!selected}
		style:width={armed
			? '1px'
			: selected
				? Math.max(4, Math.min(draft.length + 2, 36)) + 'ch'
				: undefined}
	/>
{/snippet}
{#snippet editingChip(t: Target)}
	<span class="chip max-w-full" class:armed>
		<span class="truncate text-muted-foreground">{label(t)}</span>
		<span
			class="divider"
			class:split={!t.op || t.op === '='}
			class:text-red-500={t.op?.startsWith('!')}>{t.op ? operatorOption(t.op).pill : ':'}</span
		>
		{#if armed && editing !== null && chips[editing]}<span class="truncate"
				>{shown(chips[editing])}</span
			>{/if}
		{#if multiline}
			<textarea
				bind:this={input}
				value={draft}
				oninput={(e) => change(e.currentTarget.value)}
				onkeydown={keydown}
				onfocus={begin}
				onclick={begin}
				aria-label={label(t)}
				aria-describedby="{uid}-description"
				placeholder={armed ? '' : m.shell_filter_attr_value_placeholder()}
				rows={Math.min(4, draft.split('\n').length)}
				wrap="off"
				spellcheck="false"
				autocomplete="off"
				class="in-chip min-w-0 resize-none bg-transparent outline-none placeholder:text-muted-foreground"
				style:width={armed ? '1px' : 'min(36ch, 50vw)'}
			></textarea>
		{:else}
			{@render editor()}
		{/if}
		<button
			type="button"
			aria-label={m.shell_cancel()}
			onclick={() => {
				reset();
				void focus();
			}}><X size={13} /></button
		>
	</span>
{/snippet}
<div class="flex flex-wrap items-center gap-2">
	<div bind:this={root} class="relative min-w-0 flex-[1_1_22rem]">
		<span class="sr-only" id="{uid}-description">{description}</span>
		<div
			class="bar flex flex-wrap items-center gap-1 rounded-lg border bg-background px-2 py-1 shadow-xs focus-within:border-ring focus-within:ring-2 focus-within:ring-ring/15"
		>
			<Search size={16} class="mx-1 shrink-0 text-muted-foreground" />
			{#if !raw}
				{#each defaults as f (f.key)}
					<button
						type="button"
						class="chip text-muted-foreground"
						aria-label={m.shell_filter_edit_aria({ filter: f.label + ' = ' + namedDefault(f) })}
						title={m.shell_filter_default_title()}
						onclick={() => choose({ kind: 'field', key: f.key })}
						>{f.label} <span class="divider split">:</span> {namedDefault(f)}</button
					>
				{/each}
				{#each chips as c, i (i)}
					{#if i === editing && selected}
						{@render editingChip(selected)}
					{:else}
						<span class="chip max-w-full">
							<button
								type="button"
								data-filter-pill
								class="flex min-w-0 items-center gap-1.5"
								title={name(c)}
								aria-label={m.shell_filter_edit_aria({ filter: name(c) })}
								onclick={() => edit(c, i)}
							>
								<span class="truncate text-muted-foreground">{label(c)}</span>
								<span
									class="divider"
									class:split={!c.op || c.op === '='}
									class:text-red-500={c.op?.startsWith('!')}
									>{c.op ? operatorOption(c.op).pill : ':'}</span
								>
								{#if !c.op || !isExistenceOperator(c.op)}<span class="truncate font-medium"
										>{shown(c)}</span
									>{/if}
							</button>
							<button
								type="button"
								class="remove"
								aria-label={c.kind === 'attr'
									? m.shell_filter_remove_aria({ key: c.key })
									: m.shell_filter_remove_field_aria({ label: label(c) })}
								{disabled}
								onclick={() => remove(i)}><X size={13} /></button
							>
						</span>
					{/if}
				{/each}
			{/if}
			{#if raw}<div class="flex min-w-0 flex-1 px-1 max-md:basis-[80%]">{@render rawEditor()}</div>
			{:else if !selected}<div class="flex min-w-24 flex-1 px-1">{@render editor()}</div>
			{:else if editing === null}{@render editingChip(selected)}{/if}
			<div class="ml-auto flex items-center gap-0.5">
				{#if restored}<History
						size={14}
						class="mr-1 text-muted-foreground"
						aria-label={m.shell_filter_remembered()}
					/>{/if}
				{#if chips.length || draft}<button
						class="tool"
						type="button"
						{disabled}
						title={m.shell_clear_all()}
						aria-label={m.shell_clear_all()}
						onclick={() => apply([])}><X size={15} /></button
					>{/if}
				{#if hasFilters}
					<button
						type="button"
						class="tool"
						title={raw ? m.shell_filter_chips() : m.shell_filter_raw()}
						aria-label={raw ? m.shell_filter_chips() : m.shell_filter_raw()}
						onclick={toggleRaw}
						>{#if raw}<ListFilter size={15} />{:else}<TextCursorInput size={15} />{/if}</button
					>
					{#if onModesChange}
						<SuggestionSettings
							modes={suggestionModes}
							{fields}
							hasAttributes={!!(attrs && (suggest || attrs.suggest))}
							onChange={onModesChange}
							onOpen={() => {
								opened = false;
								active = -1;
							}}
						/>
					{/if}
				{/if}
				<button
					type="button"
					class="tool border-l"
					aria-label={m.shell_filter_go()}
					title={m.shell_filter_go()}
					{disabled}
					onclick={submit}><ArrowRight size={16} /></button
				>
			</div>
		</div>
		{#if error}<div role="alert" class="mt-1 text-xs text-destructive">{error}</div>{/if}
		{#if showPanel}
			<div
				class="absolute inset-x-0 top-full z-50 mt-1 rounded-lg border bg-popover p-1 text-popover-foreground shadow-lg"
			>
				{#if editing !== null && editing < chips.length - 1}<p
						class="px-2 py-1.5 text-xs text-muted-foreground"
					>
						{m.shell_filter_replace()}
					</p>{/if}
				{#if selected && operators && operators.length > 1}
					<div class="flex flex-wrap gap-1 border-b p-1">
						{#each operators as op (op.value)}
							<button
								type="button"
								class="inline-flex items-center gap-1.5 rounded px-2 py-1.5 text-xs hover:bg-accent"
								class:bg-accent={op.value === (selected.op ?? '=')}
								aria-label={op.label}
								aria-pressed={op.value === (selected.op ?? '=')}
								title={op.label}
								onclick={() => {
									setOperator(op.value);
									void focus();
								}}
								><span class="font-mono">{op.symbol}</span
								>{#if op.value === (selected.op ?? '=')}<span>{op.label}</span>{/if}</button
							>
						{/each}
						<kbd
							class="ml-auto self-center px-2 text-xs text-muted-foreground pointer-coarse:hidden"
							aria-hidden="true">{draft ? 'Alt + ← →' : '← →'}</kbd
						>
					</div>
				{/if}
				<div
					role="listbox"
					id={uid}
					aria-label={m.shell_filter_suggestions_aria()}
					class="max-h-[min(18rem,40vh)] overflow-auto"
				>
					{#each choices as item, i (i)}
						<button
							id={uid + '-' + i}
							type="button"
							role="option"
							aria-selected={active === i}
							tabindex="-1"
							class="flex w-full items-center gap-2 rounded-md px-2.5 py-2 text-left text-sm hover:bg-accent aria-selected:bg-accent"
							onmousedown={(e) => e.preventDefault()}
							onclick={() => pick(item)}
						>
							{#if item.target.kind === 'text'}<Search size={14} />{:else}<Tag
									size={14}
									class="shrink-0 text-muted-foreground"
								/>{/if}
							<span class="truncate" class:text-muted-foreground={item.value !== undefined}
								>{item.name}</span
							>
							{#if item.value !== undefined}<span class="truncate font-medium"
									>{item.label || '""'}</span
								>{/if}
							<span
								class="ml-auto flex shrink-0 items-center gap-2 font-mono text-xs text-muted-foreground"
								><span class="max-w-28 truncate">{item.info ?? ''}</span
								>{#if item.value === undefined}<ChevronRight size={13} />{/if}</span
							>
						</button>
					{/each}
				</div>
				{#if exists}
					<button
						class="w-full rounded p-2 text-left text-sm hover:bg-accent"
						type="button"
						onclick={submit}>{m.shell_apply()} ↵</button
					>
				{:else if multiline}
					<p class="px-2.5 py-2 text-xs text-muted-foreground">{m.shell_filter_multiline_hint()}</p>
				{:else if needsMore}
					<p class="px-2.5 py-2 text-xs text-muted-foreground">
						{m.shell_filter_suggestion_prompt()}
					</p>
				{:else if loading || failed || field?.kind === 'range' || !choices.length}
					<div class="px-2.5 py-2 text-xs text-muted-foreground">
						{loading
							? m.shell_filter_loading()
							: failed
								? m.shell_filter_suggestions_unavailable()
								: field?.kind === 'range'
									? m.shell_filter_range_hint()
									: ((field?.kind === 'text' ? field.placeholder : undefined) ??
										(selected?.kind === 'attr'
											? (attrs?.valuePlaceholder ?? m.shell_filter_attr_value_placeholder())
											: attrs?.keyPlaceholder) ??
										m.shell_filter_pick())}
					</div>
				{/if}
			</div>
		{/if}
	</div>
	{@render actions?.()}
</div>

<style>
	.bar {
		min-height: 2.5rem;
	}
	.chip {
		display: inline-flex;
		align-items: center;
		gap: 0.32rem;
		border: 1px solid var(--border);
		background: var(--muted);
		border-radius: 0.375rem;
		padding: 0 0.35rem 0 0.5rem;
		min-height: 1.75rem;
		font-size: 0.8rem;
		max-width: 100%;
	}
	.chip:focus-within {
		border-color: var(--ring);
		background: var(--background);
	}
	.divider {
		font-size: 0.75rem;
		color: var(--muted-foreground);
	}
	.divider.split {
		font-size: 0;
		height: 1rem;
		border-left: 1px solid color-mix(in srgb, var(--muted-foreground) 40%, transparent);
		margin: 0 0.1rem;
	}
	.divider.text-red-500 {
		color: var(--destructive);
	}
	.chip.armed {
		background: var(--primary);
		color: var(--primary-foreground);
	}
	.chip.armed :global(*) {
		color: inherit;
	}
	.tool,
	.remove {
		display: inline-flex;
		align-items: center;
		justify-content: center;
		flex-shrink: 0;
		color: var(--muted-foreground);
		height: 1.75rem;
		width: 1.75rem;
		border-radius: 0.3rem;
	}
	.remove {
		height: 1.25rem;
		width: 1.25rem;
	}
	.tool:hover,
	.remove:hover {
		color: var(--foreground);
		background: var(--accent);
	}
	button {
		cursor: pointer;
	}
	button:disabled {
		opacity: 0.5;
		cursor: default;
	}
	.in-chip {
		font: inherit;
	}
	.raw {
		field-sizing: content;
		max-height: 8rem;
	}
	/* iOS zooms the page into a focused input whose text is under 16px. */
	@media (max-width: 767px) {
		.in-chip {
			font-size: 1rem;
		}
	}
	@media (pointer: coarse) {
		.chip,
		.tool {
			min-height: 2.25rem;
		}
		.tool {
			width: 2.25rem;
		}
		.remove {
			height: 2.25rem;
			width: 1.75rem;
			margin-right: -0.25rem;
		}
	}
</style>
