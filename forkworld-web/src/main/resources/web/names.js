// Display labels only. Keep registry types separate: e.g. minecraft:horse can be an entity or an item.
const ForkWorldNames = (() => {
  const defaults = new Map(), imported = new Map();
  function add(kind, namespace, labels) {
    for (const [path, name] of Object.entries(labels)) defaults.set(kind + '/' + namespace + ':' + path, name);
  }
  add('dimension', 'minecraft', {overworld:'主世界', the_nether:'下界', the_end:'末地'});
  add('dimension', 'unbound', {
    earth:'地球', moon:'月球', mercury:'水星', venus:'金星', mars:'火星', jupiter:'木星',
    saturn:'土星', uranus:'天王星', neptune:'海王星', pluto:'冥王星', space:'太空', orbit:'轨道',
    io:'木卫一', europa:'木卫二', ganymede:'木卫三', callisto:'木卫四', titan:'土卫六',
  });
  add('structure', 'minecraft', {
    ancient_city:'远古城市', stronghold:'要塞', fortress:'下界要塞', monument:'海底神殿',
    mansion:'林地府邸', mineshaft:'废弃矿井', mineshaft_mesa:'恶地废弃矿井', end_city:'末地城',
    trail_ruins:'古迹废墟', trial_chambers:'试炼密室', ruined_portal:'废弃传送门', bastion_remnant:'堡垒遗迹',
    village_plains:'平原村庄', village_taiga:'针叶林村庄', village_snowy:'雪原村庄', village_desert:'沙漠村庄',
    village_savanna:'热带草原村庄', pillager_outpost:'掠夺者前哨站', swamp_hut:'沼泽小屋',
    buried_treasure:'埋藏的宝藏', shipwreck:'沉船', desert_pyramid:'沙漠神殿', jungle_pyramid:'丛林神庙',
    igloo:'雪屋', ocean_ruin_cold:'冷水海底废墟', ocean_ruin_warm:'暖水海底废墟',
  });
  add('structure','unbound',{io_loki_bell:'洛基之钟',europa_sleeping_ark:'沉睡方舟',
    titan_kraken_beacon:'克拉肯信标',titan_huygens_probe:'惠更斯探测器'});
  add('entity', 'minecraft', {
    horse:'马', donkey:'驴', mule:'骡', skeleton_horse:'骷髅马', zombie_horse:'僵尸马', camel:'骆驼',
    pig:'猪', strider:'炽足兽', llama:'羊驼', minecart:'矿车', boat:'船', happy_ghast:'快乐恶魂',
  });
  add('entity', 'unbound', {rocket:'火箭', spaceship:'飞船', ship:'飞船', freighter:'货船'});
  add('item', 'unbound', {
    freighter_key:'货船钥匙', meteoric_iron:'陨铁', peridot:'橄榄石', pallasite_olivine:'陨铁橄榄石',
    pallasite:'橄榄陨铁', shipyard_console:'船坞控制台', launch_pad:'发射台', rocket:'火箭',
  });
  add('item', 'mekanism', {digital_miner:'数字型采矿机', atomic_disassembler:'原子分解机', configurator:'配置器'});
  add('item', 'fluxnetworks', {flux_plug:'通量插头', flux_point:'通量接入点', flux_controller:'通量控制器'});
  add('item', 'minecraft', {
    air:'空气', stone:'石头', cobblestone:'圆石', deepslate:'深板岩', cobbled_deepslate:'深板岩圆石',
    dirt:'泥土', grass_block:'草方块', gravel:'沙砾', sand:'沙子', glass:'玻璃', obsidian:'黑曜石',
    netherrack:'下界岩', end_stone:'末地石', chest:'箱子', ender_chest:'末影箱', shulker_box:'潜影盒',
    crafting_table:'工作台', furnace:'熔炉', torch:'火把', ladder:'梯子', hopper:'漏斗', tnt:'TNT',
    piston:'活塞', sticky_piston:'黏性活塞', redstone:'红石粉', redstone_block:'红石块', repeater:'红石中继器',
    comparator:'红石比较器', observer:'侦测器', lever:'拉杆', bucket:'桶', water_bucket:'水桶', lava_bucket:'熔岩桶',
    coal:'煤炭', charcoal:'木炭', copper_ingot:'铜锭', iron_ingot:'铁锭', gold_ingot:'金锭', diamond:'钻石',
    emerald:'绿宝石', lapis_lazuli:'青金石', quartz:'下界石英', netherite_ingot:'下界合金锭', stick:'木棍',
    elytra:'鞘翅', firework_rocket:'烟花火箭', shield:'盾牌', bow:'弓', arrow:'箭', crossbow:'弩',
    trident:'三叉戟', mace:'重锤', flint_and_steel:'打火石', shears:'剪刀', fishing_rod:'钓鱼竿',
    ender_pearl:'末影珍珠', ender_eye:'末影之眼', totem_of_undying:'不死图腾', experience_bottle:'附魔之瓶',
    apple:'苹果', golden_apple:'金苹果', golden_carrot:'金胡萝卜', bread:'面包', cooked_beef:'牛排',
    cooked_porkchop:'熟猪排', baked_potato:'烤马铃薯', carrot:'胡萝卜', potato:'马铃薯',
    book:'书', enchanted_book:'附魔书', paper:'纸', map:'空地图', filled_map:'地图', compass:'指南针',
    saddle:'鞍', lead:'拴绳', name_tag:'命名牌', gunpowder:'火药', bone:'骨头', bone_meal:'骨粉',
  });
  for (const [material, prefix] of Object.entries({wooden:'木',stone:'石',copper:'铜',iron:'铁',golden:'金',diamond:'钻石',netherite:'下界合金'})) {
    for (const [type, suffix] of Object.entries({sword:'剑',pickaxe:'镐',axe:'斧',shovel:'锹',hoe:'锄',spear:'矛',
      helmet:'头盔',chestplate:'胸甲',leggings:'护腿',boots:'靴'}))
      defaults.set('item/minecraft:' + material + '_' + type, prefix + suffix);
  }
  add('component', 'minecraft', {
    damage:'损耗值', max_damage:'最大耐久', repair_cost:'修复费用', custom_name:'自定义名称',
    item_name:'物品名称', enchantments:'附魔', stored_enchantments:'存储的附魔', lore:'物品描述',
    custom_data:'自定义数据', custom_model_data:'自定义模型数据', container:'容器内容', bundle_contents:'收纳袋内容',
    unbreakable:'无法破坏', attribute_modifiers:'属性修饰符', potion_contents:'药水内容', dyed_color:'染色颜色',
    food:'食物属性', max_stack_size:'堆叠上限', block_entity_data:'方块实体数据', entity_data:'实体数据',
  });

  const han = /[\u3400-\u9fff]/;
  function name(kind, id) {
    const key = kind + '/' + id;
    const base = defaults.get(key), custom = imported.get(key);
    if (base && !han.test(custom || '')) return base;
    return custom || base;
  }
  function label(kind, id) {
    const text = name(kind, id);
    return text && text !== id ? text + ' · ' + id : id;
  }
  function ingest(data) {
    const next = new Map();
    function put(kind, id, value) {
      if (!/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(id) || id.length > 256 || typeof value !== 'string') return;
      const text = value.replace(/§[0-9a-fklmnor]/gi, '').trim();
      if (!text || text.length > 160 || /[\x00-\x1f\u202a-\u202e\u2066-\u2069]/.test(text)) return;
      const key = kind + '/' + id;
      if (han.test(text) || !han.test(next.get(key) || imported.get(key) || '')) next.set(key, text);
    }
    for (const [field, kind] of Object.entries({structures:'structure',names:'item',dimensions:'dimension',entities:'entity',components:'component'})) {
      for (const [id, value] of Object.entries(data[field] || {})) put(kind, id, value);
    }
    for (const [key, value] of Object.entries(data)) {
      const structure = /^structure\.([a-z0-9_-]+)\.(.+)\.name$/.exec(key);
      if (structure) put('structure', structure[1] + ':' + structure[2], value);
      const match = /^(item|block|entity|dimension|planet|component|data_component_type)\.([a-z0-9_-]+)\.(.+)$/.exec(key);
      if (!match) continue;
      const [, type, ns, path] = match;
      const kind = ({block:'item', planet:'dimension', data_component_type:'component'})[type] || type;
      put(kind, ns + ':' + path, value);
      if (path.includes('.')) put(kind, ns + ':' + path.replaceAll('.', '/'), value);
    }
    if (next.size > 100000) throw Error('单份名称表过大');
    for (const [k,v] of next) imported.set(k,v);
    return next.size;
  }
  function exportNames() {
    const data = {structures:{}, names:{}, dimensions:{}, entities:{}, components:{}};
    for (const [key, text] of imported) {
      const i = key.indexOf('/');
      const field = {structure:'structures', item:'names', dimension:'dimensions', entity:'entities', component:'components'}[key.slice(0,i)];
      data[field][key.slice(i+1)] = text;
    }
    return data;
  }
  return {name, label, ingest, exportNames, clear: () => imported.clear(), count: () => imported.size};
})();
if (typeof globalThis !== 'undefined') globalThis.ForkWorldNames = ForkWorldNames;
