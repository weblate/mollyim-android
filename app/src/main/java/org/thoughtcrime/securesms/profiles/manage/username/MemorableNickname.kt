/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.profiles.manage.username

import java.security.SecureRandom

/**
 * Three independent words and four digits give 512³ × 10,000 distinct nicknames (about 40 bits).
 * Separators keep word boundaries unambiguous even in case-insensitive username lookups.
 */
internal fun generateMemorableNickname(nextInt: (Int) -> Int = SecureRandom()::nextInt): String {
  fun word() = words[nextInt(words.size)]
  val prefix = "${word()}_${word()}_${word()}"
  return prefix + nextInt(10_000).toString().padStart(4, '0')
}

// Original English word list curated for Collie. Keep words short, lowercase and ASCII in every locale.
private val words = """
  acorn alder alley almond alpine amber anchor angel ant antler anvil apple apron arch arctic arrow
  art artist ash aspen atlas aurora autumn avenue axis azure badge badger bagel baker ballet bamboo
  banana banjo barrel basil basket bass bat bay beach bead bean bear bee beech beet beetle
  bell belt bench berry bike birch bird bloom blue board boat bolt bonnet bonsai book boot
  bottle bowl branch brass bread breeze brick bridge brook broom brush bubble bucket bud bun bunny
  butter button cabin cactus cake calf camel camera camp candle candy canoe canvas canyon cap cape
  card carpet carrot cart castle cat cave cedar cello chair chalk charm chart cheese cherry chess
  chili chime chip chisel circle clay cliff clock cloud clover club coal coast coat cocoa coffee
  coin comet cookie copper coral corn cosmos cotton couch cove crab cradle crane creek crest crown
  cube cup curl dahlia daisy dance dawn day deer delta denim desert desk dew dish dock
  dog donut door dove dragon dream drift drop drum duck dune dusk dust eagle earth echo
  edge egg elk elm ember engine falcon farm fence fern ferry field fig fin finch fire
  fish flag flake flame flash fleece flight flour flower flute foam fog forest fork fox frog
  frost fruit fur galaxy game garden garlic garnet gate gem gift ginger glass glider globe glove
  glow gold goose grain grape grass gray green grove guitar gull hammer harbor harp hat hawk
  hazel heart hedge helmet hill hive honey hook hoop horse house hut ice igloo ink iris
  island ivory ivy jacket jade jam jar jazz jelly jet jewel joy juice jump jungle kayak
  kettle key kite kitten kiwi koala ladder lagoon lake lamp lark lava leaf lemon lens letter
  light lilac lily lime lion llama loaf lock log loom lotus luck lunch lynx magnet mail
  mango map maple marble market marsh mast match meadow medal melon meteor milk mint mirror mist
  moon moss motor mouse muffin music nectar needle nest net night noodle north note nutmeg oak
  oat ocean olive onion opal orange orbit orchid otter oven owl paddle page paint palace palm
  pan panda paper parcel park pasta path pea pear pearl pebble pen pencil pepper pesto piano
  pie pillow pilot pine pink pixel pizza planet plant plate plum plume pocket polo pond pony
  pool poppy potato prism puffin puppy puzzle quail quartz quilt rabbit radar radio raft rain ranch
  raven reef ribbon rice ridge ring river road robin rock rocket roof rope rose ruby rug
  rust sail salad salmon salt sand satin scarf sea seal seed shadow shale shark sheep shell
  ship shoe shore shovel silk silver skate sky sled slope snail snow soap sock song soup
  spark spice spider spoon spring spruce square star stone storm stream sugar summer sun sunset sushi
  swan syrup table tea tent thread ticket tiger tile toad toast tomato tower trail train tree
  truck tulip tunnel turtle valley van vase velvet vine violet violin wagon wall walnut water wave
  web whale wheat wheel willow wind window wing winter wolf wool yarn yellow yogurt zebra zinc
""".trimIndent().split(' ', '\n')
