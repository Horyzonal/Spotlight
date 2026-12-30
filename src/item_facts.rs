//! Facts from effective stack components and SDK default-state block metadata.
//! Never infer mechanics from item names; absent SDK data stays absent.

use mod_api::{ClientHost, ComponentId, HostBlockStates, ItemResource, ItemStack, Tag};

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ItemFacts {
    pub metadata: Vec<String>,
    pub cards: Vec<(String, String)>,
    pub summary: Option<String>,
}

impl ItemFacts {
    pub fn read(host: &dyn ClientHost, stack: &ItemStack) -> Self {
        if stack.item().id(host) == "minecraft:air" {
            return Self::default();
        }
        let resource = ItemResource::of(stack);
        let mut facts = Self::components(
            |id| resource.value(host, &ComponentId::new(id).unwrap()),
            &|key| host.translate(key),
            || host.local_player().and_then(|_| host.jukebox_song(stack)),
        );
        if let Some(block) = host.item_block(stack.item()) {
            facts.block(host, block);
        }
        facts
    }

    fn card(&mut self, label: &str, value: impl Into<String>) {
        self.cards.push((label.into(), value.into()));
    }

    fn components(
        mut get: impl FnMut(&str) -> Option<Tag>,
        translate: &dyn Fn(&str) -> Option<String>,
        resolve_song: impl FnOnce() -> Option<mod_api::JukeboxSongInfo>,
    ) -> Self {
        let mut facts = Self::default();
        if let Some(max) = get("minecraft:max_stack_size")
            .as_ref()
            .and_then(integer)
            .filter(|n| *n > 0)
        {
            facts.metadata.push(format!("stack:{max}"));
            facts.card("Max stack", max.to_string());
            facts.summary = Some(format!("Stack {max}"));
        }
        let max_damage = get("minecraft:max_damage")
            .as_ref()
            .and_then(integer)
            .filter(|n| *n > 0);
        let durability = max_damage.map(|max| {
            let damage = get("minecraft:damage")
                .as_ref()
                .and_then(integer)
                .unwrap_or(0);
            let value = format!("{} / {max}", max - damage.clamp(0, max));
            facts.metadata.push(format!("durability:{max}"));
            let suffix = if get("minecraft:unbreakable").is_some() {
                " (unbreakable)"
            } else {
                ""
            };
            facts.card("Durability", format!("{value}{suffix}"));
            value
        });
        let enchantability = get("minecraft:enchantable")
            .as_ref()
            .and_then(|tag| tag.get("value"))
            .and_then(integer);
        if let Some(value) = enchantability {
            facts.card("Enchantability", value.to_string());
        }
        let food = get("minecraft:food");
        if food.is_some() {
            facts.metadata.push("is:food".into());
        }
        let nutrition = food
            .as_ref()
            .and_then(|tag| tag.get("nutrition"))
            .and_then(integer);
        let saturation = food
            .as_ref()
            .and_then(|tag| tag.get("saturation"))
            .and_then(number);
        if let Some(value) = nutrition {
            facts.card("Nutrition", format!("{value} hunger points"));
        }
        if let Some(value) = saturation {
            facts.card(
                "Saturation",
                format!("{} points (before hunger cap)", decimal(value)),
            );
        }
        // Effective enchantments only, not stored enchantments or a glint override.
        if let Some(Tag::Compound(levels)) = get("minecraft:enchantments")
            && levels
                .values()
                .any(|level| matches!(integer(level), Some(1..=255)))
        {
            facts.metadata.push("is:enchanted".into());
        }
        let mut effects = Vec::new();
        if let Some(consume) = get("minecraft:consumable") {
            if let Some(seconds) = consume.get("consume_seconds").and_then(number) {
                facts.card("Consume duration", format!("{} seconds", decimal(seconds)));
            }
            if let Some(Tag::List(values)) = consume.get("on_consume_effects") {
                for effect in values {
                    facts.consume_effect(effect, &mut effects, translate);
                }
            }
        }
        let equipment = get("minecraft:equippable")
            .as_ref()
            .and_then(|tag| tag.get("slot"))
            .and_then(string);
        if let Some(slot) = &equipment {
            facts.card("Equipment slot", slot.clone());
        }
        let song_summary = get("minecraft:jukebox_playable").and_then(|playable| {
            let (title, duration, comparator) = if let Some(song) = resolve_song() {
                let title = match &song.description.content {
                    mod_api::text::TextContent::Translatable { key, arguments, .. }
                        if arguments.is_empty() && song.description.children.is_empty() =>
                    {
                        translate(key)
                    }
                    _ => None,
                };
                (
                    Some(title.unwrap_or_else(|| song.description.plain())),
                    Some(f64::from(song.length_ticks) / 20.0),
                    Some(i64::from(song.comparator_output)),
                )
            } else {
                // Inline songs are not handled by Host::jukebox_song.
                let song = playable.get("song").unwrap_or(&playable);
                (
                    song.get("description").and_then(|tag| {
                        text(tag).or_else(|| {
                            tag.get("translate")
                                .and_then(string)
                                .and_then(|key| translate(&key))
                        })
                    }),
                    song.get("length_in_seconds")
                        .and_then(number)
                        .filter(|n| *n >= 0.0),
                    song.get("comparator_output").and_then(integer),
                )
            };
            if let Some(title) = title {
                facts.card("Track", title);
            }
            if let Some(seconds) = duration {
                facts.card("Track duration", format!("{} seconds", decimal(seconds)));
            }
            let value = comparator.filter(|n| (0..=15).contains(n))?;
            facts.card("Comparator output", value.to_string());
            let seconds = duration? as u64;
            Some(format!(
                "Comparator {value} · {}:{:02}",
                seconds / 60,
                seconds % 60
            ))
        });
        if let Some(attributes) = get("minecraft:attribute_modifiers") {
            let list = match &attributes {
                Tag::List(list) => Some(list),
                _ => match attributes.get("modifiers") {
                    Some(Tag::List(list)) => Some(list),
                    _ => None,
                },
            };
            if let Some(list) = list {
                for entry in list {
                    if let (Some(attribute), Some(amount), Some(operation)) = (
                        entry.get("type").and_then(string),
                        entry.get("amount").and_then(number),
                        entry.get("operation").and_then(string),
                    ) {
                        let slot = entry
                            .get("slot")
                            .and_then(string)
                            .unwrap_or_else(|| "any".into());
                        let attribute = attribute
                            .strip_prefix("minecraft:")
                            .and_then(|name| translate(&format!("attribute.name.{name}")))
                            .unwrap_or(attribute);
                        facts.card(
                            &format!("Attribute bonus [{slot}]"),
                            format!("{attribute} {} ({operation})", decimal(amount)),
                        );
                    }
                }
            }
        }
        facts.summary = if let (Some(nutrition), Some(saturation)) = (nutrition, saturation) {
            Some(format!(
                "Hunger {nutrition} · Saturation {}{}",
                decimal(saturation),
                if effects.is_empty() {
                    String::new()
                } else {
                    format!(" · {}", effects.join(", "))
                }
            ))
        } else if song_summary.is_some() {
            song_summary
        } else if let Some(value) = durability {
            Some(format!("Durability {value}"))
        } else if let Some(slot) = equipment {
            Some(format!("Equipment: {slot}"))
        } else if let Some(value) = enchantability {
            Some(format!("Enchantability {value}"))
        } else if !effects.is_empty() {
            Some(effects.join(", "))
        } else {
            facts.summary
        };
        facts
    }

    fn consume_effect(
        &mut self,
        effect: &Tag,
        summary: &mut Vec<String>,
        translate: &dyn Fn(&str) -> Option<String>,
    ) {
        let name = |id: String| {
            let key = id.replace([':', '/'], ".");
            translate(&format!("effect.{key}")).unwrap_or(id)
        };
        let Some(kind) = effect.get("type").and_then(string) else {
            return;
        };
        match kind.strip_prefix("minecraft:").unwrap_or(&kind) {
            "apply_effects" => {
                let percent = effect
                    .get("probability")
                    .and_then(number)
                    .filter(|p| (0.0..1.0).contains(p))
                    .map(|p| decimal(p * 100.0));
                let chance = percent
                    .as_ref()
                    .map_or(String::new(), |p| format!(" ({p}% chance)"));
                let short = percent.map_or(String::new(), |p| format!(" ({p}%)"));
                if let Some(Tag::List(effects)) = effect.get("effects") {
                    for instance in effects {
                        let Some(id) = instance.get("id").and_then(string) else {
                            continue;
                        };
                        let name = name(id);
                        let level = instance
                            .get("amplifier")
                            .and_then(integer)
                            .filter(|n| *n > 0)
                            .map_or(String::new(), |n| {
                                let level = translate(&format!("potion.potency.{n}"))
                                    .unwrap_or_else(|| n.saturating_add(1).to_string());
                                format!(" {level}")
                            });
                        let duration = instance.get("duration").and_then(integer).map_or(
                            String::new(),
                            |ticks| {
                                if ticks == -1 {
                                    " infinite".into()
                                } else {
                                    format!(" {}s", decimal(ticks as f64 / 20.0))
                                }
                            },
                        );
                        self.card("Effect", format!("{name}{level}{duration}{chance}"));
                        summary.push(format!("{name}{level}{short}"));
                    }
                }
            }
            "remove_effects" => {
                let names = effect.get("effects").and_then(|tag| match tag {
                    Tag::String(value) => Some(name(value.to_string_lossy())),
                    Tag::List(list) => Some(
                        list.iter()
                            .filter_map(string)
                            .map(name)
                            .collect::<Vec<_>>()
                            .join(", "),
                    ),
                    _ => None,
                });
                if let Some(names) = names.filter(|s| !s.is_empty()) {
                    self.card("Removes", &names);
                    summary.push(format!("removes {names}"));
                }
            }
            "clear_all_effects" => {
                self.card("Item", "Clears all status effects");
                summary.push("clears all effects".into());
            }
            "teleport_randomly" => {
                if let Some(diameter) = effect.get("diameter").and_then(number) {
                    self.card(
                        "Item",
                        format!("Random teleport within {} blocks", decimal(diameter)),
                    );
                }
                summary.push("random teleport".into());
            }
            "play_sound" => self.card("Item", "Plays sound on consume"),
            _ => self.card("Item", "Other consume effect"),
        }
    }

    fn block(&mut self, host: &dyn ClientHost, block: mod_api::BlockKey) {
        let Some(state) = host.block_state_default(block) else {
            return;
        };
        let states = host.block_states();
        let mut cards = Vec::new();
        if let Some(hardness) = states.destroy_speed(state).filter(|n| n.is_finite()) {
            cards.push((
                "Hardness".into(),
                if hardness < 0.0 {
                    "Unbreakable".into()
                } else {
                    format!("{hardness:?}")
                },
            ));
        }
        if let Some(resistance) = states.explosion_resistance(state).filter(|n| n.is_finite()) {
            cards.push(("Blast resistance".into(), format!("{resistance:?}")));
        }
        if let Some(light) = states.light_emission(state).filter(|n| *n <= 15) {
            self.metadata.push(format!("light:{light}"));
            cards.push(("Light emission".into(), format!("{light} / 15")));
        }
        if let Some(reaction) = states.push_reaction(state) {
            let name = match reaction {
                mod_api::PushReaction::PushPull => "normal",
                mod_api::PushReaction::Push => "push only",
                mod_api::PushReaction::Popped => "destroy",
                mod_api::PushReaction::Immoveable => "block",
                mod_api::PushReaction::IgnoreEntity => "ignore",
            };
            cards.push(("Piston".into(), name.into()));
        }
        let required = states.requires_correct_tool(state);
        if let Some(required) = required {
            cards.push((
                "Harvest".into(),
                if required {
                    "correct tool required"
                } else {
                    "no tool required"
                }
                .into(),
            ));
        }
        // Query authoritative tags each load/refresh. A display tool is not a minimum harvest tier.
        for tool in ["pickaxe", "axe", "shovel", "hoe"] {
            let tag = format!("minecraft:mineable/{tool}");
            if host.block_in_tag(block, &tag) == Some(true) {
                self.metadata.push(format!("tool:{tool}"));
            }
        }
        if let Some(tier) = minimum_tier(required, |tier| {
            host.block_in_tag(block, &format!("minecraft:needs_{tier}_tool"))
        }) {
            self.metadata.push(format!("tier:{tier}"));
            cards.push(("Minimum tier".into(), tier.into()));
        }
        if host.block_in_tag(block, "minecraft:logs") == Some(true) {
            self.metadata.push("tag:logs".into());
        }
        if let Some(tags) = host.tags().block_tags(block) {
            for tag in tags.into_iter().filter_map(|tag| host.tags().name(tag)) {
                let tag = tag.to_string();
                let path = tag.split_once(':').map_or(tag.as_str(), |(_, path)| path);
                if tag.contains(":mineable/")
                    || path.starts_with("needs_")
                    || path.starts_with("incorrect_for_")
                {
                    cards.push(("Tool tag".into(), format!("#{tag}")));
                }
            }
        }
        cards.append(&mut self.cards);
        self.cards = cards;
    }

    /// Read on the UI thread when the selected item changes or on a client tick.
    /// The SDK's destroy-progress handle requires ServerHost, so never invent a client estimate.
    pub fn context(&mut self, host: &dyn ClientHost, stack: &ItemStack) {
        let Some(block) = host.item_block(stack.item()) else {
            return;
        };
        let Some(state) = host.block_state_default(block) else {
            return;
        };
        let Some(player) = host.local_player() else {
            self.card("Mining", "join a world for held-tool context");
            return;
        };
        let held = host.local_held_stack(mod_api::Hand::Main);
        self.card(
            "Held",
            held.as_ref()
                .map_or_else(|| "empty hand".into(), |held| host.hover_name(held)),
        );
        if let Some(qualifies) = player.has_correct_tool_for_drops(host, state) {
            self.card(
                "Held harvest",
                format!(
                    "{} (tool check only)",
                    if qualifies {
                        "qualifies"
                    } else {
                        "does not qualify"
                    }
                ),
            );
        }
        if let Some(ground) = player.entity().on_ground(host) {
            self.card("On ground", ground.to_string());
        }
        self.card("Assumption", "Default block state; not target state");
    }
}

fn minimum_tier(
    required: Option<bool>,
    mut member: impl FnMut(&str) -> Option<bool>,
) -> Option<&'static str> {
    if required != Some(true) {
        return None;
    }
    for tier in ["diamond", "iron", "stone"] {
        // An unavailable higher-priority tag cannot be treated as a negative.
        if member(tier)? {
            return Some(tier);
        }
    }
    None
}

fn integer(tag: &Tag) -> Option<i64> {
    match tag {
        Tag::Byte(n) => Some(i64::from(*n)),
        Tag::Short(n) => Some(i64::from(*n)),
        Tag::Int(n) => Some(i64::from(*n)),
        Tag::Long(n) => Some(*n),
        _ => None,
    }
}
fn number(tag: &Tag) -> Option<f64> {
    let value = match tag {
        Tag::Float(n) => f64::from(f32::from_bits(*n)),
        Tag::Double(n) => f64::from_bits(*n),
        _ => integer(tag)? as f64,
    };
    value.is_finite().then_some(value)
}
fn string(tag: &Tag) -> Option<String> {
    if let Tag::String(value) = tag {
        Some(value.to_string_lossy())
    } else {
        None
    }
}
fn text(tag: &Tag) -> Option<String> {
    string(tag).or_else(|| tag.get("text").and_then(string))
}
fn decimal(value: f64) -> String {
    format!("{value:.2}")
        .trim_end_matches('0')
        .trim_end_matches('.')
        .to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;
    fn facts(components: &[(&str, Tag)], damage: u32) -> ItemFacts {
        ItemFacts::components(
            |id| {
                if id == "minecraft:damage" {
                    return Some(Tag::Long(i64::from(damage)));
                }
                components
                    .iter()
                    .find(|(key, _)| *key == id)
                    .map(|(_, value)| value.clone())
            },
            &|_| None,
            || None,
        )
    }
    fn s(value: &str) -> Tag {
        Tag::String(value.into())
    }

    #[test]
    fn minimum_harvest_tier_uses_authoritative_tags_not_display_tool() {
        assert_eq!(
            minimum_tier(Some(true), |tier| Some(tier == "iron")),
            Some("iron")
        );
        assert_eq!(
            minimum_tier(Some(true), |tier| Some(tier == "stone")),
            Some("stone")
        );
        assert_eq!(minimum_tier(Some(true), |_| Some(true)), Some("diamond"));
        assert_eq!(minimum_tier(Some(true), |_| Some(false)), None);
        assert_eq!(minimum_tier(Some(true), |_| None), None);
        assert_eq!(
            minimum_tier(Some(true), |tier| match tier {
                "diamond" => Some(false),
                "iron" => None,
                _ => Some(true),
            }),
            None
        );
        assert_eq!(
            minimum_tier(Some(false), |_| panic!("no tool required")),
            None
        );
        assert_eq!(minimum_tier(None, |_| panic!("unknown requirement")), None);
    }

    #[test]
    fn absent_metadata_is_not_fabricated() {
        assert_eq!(facts(&[], 0), ItemFacts::default());
        assert!(
            facts(
                &[
                    ("minecraft:max_stack_size", Tag::Int(-1)),
                    ("minecraft:max_damage", Tag::Int(0))
                ],
                0
            )
            .metadata
            .is_empty()
        );
    }

    #[test]
    fn incomplete_components_do_not_supply_missing_facts() {
        let f = ItemFacts::components(
            |id| match id {
                "minecraft:max_stack_size" => Some(Tag::Int(64)),
                "minecraft:food" => Some(Tag::compound([
                    ("nutrition", Tag::Int(4)),
                    ("saturation", Tag::Double(f64::NAN.to_bits())),
                ])),
                "minecraft:enchantments" => Some(Tag::compound([
                    ("test:zero", Tag::Int(0)),
                    ("test:over", Tag::Int(256)),
                    ("test:unknown", s("unknown")),
                ])),
                "minecraft:stored_enchantments" => {
                    Some(Tag::compound([("test:book", Tag::Int(1))]))
                }
                "minecraft:enchantment_glint_override" => Some(Tag::Byte(1)),
                _ => None,
            },
            &|_| None,
            || panic!("not playable"),
        );
        assert_eq!(f.metadata, ["stack:64", "is:food"]);
        assert_eq!(f.summary.as_deref(), Some("Stack 64"));
        assert_eq!(
            f.cards,
            [
                ("Max stack".into(), "64".into()),
                ("Nutrition".into(), "4 hunger points".into()),
            ]
        );
        let partial = Tag::compound([("comparator_output", Tag::Int(16))]);
        assert_eq!(
            facts(&[("minecraft:jukebox_playable", partial)], 0),
            ItemFacts::default()
        );
    }

    #[test]
    fn food_durability_equipment_and_enchantments_follow_java_priority() {
        let components = [
            ("minecraft:max_stack_size", Tag::Int(1)),
            ("minecraft:max_damage", Tag::Int(100)),
            (
                "minecraft:unbreakable",
                Tag::compound([] as [(&str, Tag); 0]),
            ),
            (
                "minecraft:equippable",
                Tag::compound([("slot", s("mainhand"))]),
            ),
            (
                "minecraft:enchantable",
                Tag::compound([("value", Tag::Int(15))]),
            ),
            (
                "minecraft:enchantments",
                Tag::compound([("minecraft:sharpness", Tag::Int(2))]),
            ),
        ];
        let f = facts(&components, 110);
        assert_eq!(f.summary.as_deref(), Some("Durability 0 / 100"));
        assert!(
            f.cards
                .contains(&("Durability".into(), "0 / 100 (unbreakable)".into()))
        );
        assert_eq!(f.metadata, ["stack:1", "durability:100", "is:enchanted"]);
        let food = Tag::compound([
            ("nutrition", Tag::Int(4)),
            ("saturation", Tag::Float(2.4f32.to_bits())),
        ]);
        let f = facts(&[("minecraft:food", food)], 0);
        assert_eq!(f.summary.as_deref(), Some("Hunger 4 · Saturation 2.4"));
        assert_eq!(f.metadata, ["is:food"]);
        assert!(
            f.cards
                .contains(&("Saturation".into(), "2.4 points (before hunger cap)".into()))
        );
        assert!(
            !facts(
                &[(
                    "minecraft:enchantments",
                    Tag::compound([] as [(&str, Tag); 0])
                )],
                0
            )
            .metadata
            .contains(&"is:enchanted".into())
        );
    }

    #[test]
    fn resolved_song_uses_registry_data_and_keeps_food_summary_priority() {
        let song = mod_api::JukeboxSongInfo::new(
            mod_api::Identifier::parse("test:track").unwrap(),
            mod_api::Identifier::parse("test:sound").unwrap(),
            3701,
            7,
            mod_api::Text::translate("test.title", vec![]),
        );
        let resolved = |food: Option<Tag>| {
            ItemFacts::components(
                |key| match key {
                    "minecraft:jukebox_playable" => Some(s("test:track")),
                    "minecraft:max_damage" => Some(Tag::Int(100)),
                    "minecraft:food" => food.clone(),
                    _ => None,
                },
                &|key| (key == "test.title").then(|| "A track".into()),
                || Some(song.clone()),
            )
        };
        let f = resolved(None);
        assert!(f.cards.contains(&("Track".into(), "A track".into())));
        assert_eq!(f.summary.as_deref(), Some("Comparator 7 · 3:05"));
        assert!(
            f.cards
                .contains(&("Track duration".into(), "185.05 seconds".into()))
        );
        let food = Tag::compound([
            ("nutrition", Tag::Int(4)),
            ("saturation", Tag::Float(2.4f32.to_bits())),
        ]);
        let f = resolved(Some(food));
        assert_eq!(f.summary.as_deref(), Some("Hunger 4 · Saturation 2.4"));
    }

    #[test]
    fn consume_effects_and_inline_song_are_actual_data() {
        let consume = Tag::compound([
            ("consume_seconds", Tag::Float(1.6f32.to_bits())),
            (
                "on_consume_effects",
                Tag::List(vec![Tag::compound([
                    ("type", s("minecraft:apply_effects")),
                    ("probability", Tag::Float(0.8f32.to_bits())),
                    (
                        "effects",
                        Tag::List(vec![Tag::compound([
                            ("id", s("minecraft:hunger")),
                            ("duration", Tag::Int(600)),
                            ("amplifier", Tag::Int(1)),
                        ])]),
                    ),
                ])]),
            ),
        ]);
        let localized = ItemFacts::components(
            |id| match id {
                "minecraft:consumable" => Some(consume.clone()),
                "minecraft:food" => Some(Tag::compound([
                    ("nutrition", Tag::Int(4)),
                    ("saturation", Tag::Int(2)),
                ])),
                _ => None,
            },
            &|key| match key {
                "effect.minecraft.hunger" => Some("Hunger".into()),
                "potion.potency.1" => Some("II".into()),
                _ => None,
            },
            || None,
        );
        assert_eq!(
            localized.summary.as_deref(),
            Some("Hunger 4 · Saturation 2 · Hunger II (80%)")
        );
        assert!(
            localized
                .cards
                .contains(&("Effect".into(), "Hunger II 30s (80% chance)".into()))
        );
        let f = facts(&[("minecraft:consumable", consume)], 0);
        assert!(f.cards.contains(&(
            "Effect".into(),
            "minecraft:hunger 2 30s (80% chance)".into()
        )));
        assert_eq!(f.summary.as_deref(), Some("minecraft:hunger 2 (80%)"));
        let song = Tag::compound([(
            "song",
            Tag::compound([
                ("description", Tag::compound([("text", s("A track"))])),
                ("length_in_seconds", Tag::Float(185f32.to_bits())),
                ("comparator_output", Tag::Int(1)),
            ]),
        )]);
        assert_eq!(
            facts(&[("minecraft:jukebox_playable", song)], 0)
                .summary
                .as_deref(),
            Some("Comparator 1 · 3:05")
        );
        assert!(
            facts(
                &[(
                    "minecraft:jukebox_playable",
                    Tag::compound([("song", s("minecraft:13"))])
                )],
                0
            )
            .cards
            .is_empty()
        );
        let clear = Tag::compound([(
            "on_consume_effects",
            Tag::List(vec![Tag::compound([(
                "type",
                s("minecraft:clear_all_effects"),
            )])]),
        )]);
        assert_eq!(
            facts(&[("minecraft:consumable", clear)], 0)
                .summary
                .as_deref(),
            Some("clears all effects")
        );
    }
}
