package autogroups;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import com.google.gson.Gson;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.TagKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.*;
import net.minecraft.world.item.crafting.*;

import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.ModContainer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.RecipesUpdatedEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.Tags;

import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.api.EmiApi;

@Mod(value = "autogroups", dist = Dist.CLIENT)
public class AutoGroups
{
    static final Logger LOGGER = LoggerFactory.getLogger("autogroups");

    // group byt shape true: should we have a group for stairs containing oak stairs cobble stairs stone stairs?
    // group by shape false: should we have a group for cobblestone containing cobblestone stairs, cobblestone slab?
    // dumpIds true: when we generate the groups, also dump a list of all the JEI entries that are currently loaded. can help debug/create new groups
    // dumpIds false: don't do that
    static ModConfigSpec.BooleanValue groupByShape, dumpIds;
    static ModConfigSpec.ConfigValue<List<? extends String>> suppressedGroups, skippedBlocks;
    static volatile RecipeManager recipes;
    static volatile HolderLookup.Provider provider;

    public AutoGroups(ModContainer container) {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        groupByShape = builder.comment("Group by shape")
            .define("groupByShape", false);
        dumpIds = builder.comment("dump JEI entries to logs folder")
            .define("dumpIds", false);
        suppressedGroups = builder.comment("If a group by this name would be generated, do not generate it.")
            .defineListAllowEmpty("suppressedGroups", List.of(), () -> "", o -> o instanceof String);
        skippedBlocks = builder.comment("When attempting to put `block` in a group, skip the first n times we would")
            .defineListAllowEmpty("skippedBlocks", List.of(), () -> "minecraft:stone=1",
            o -> o instanceof String entry && entry.matches("[a-z0-9_.-]+:[a-z0-9_./-]+=\\d{1,6}"));

        container.registerConfig(ModConfig.Type.CLIENT, builder.build());
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
        NeoForge.EVENT_BUS.addListener((RecipesUpdatedEvent event) -> {
            recipes = event.getRecipeManager();
            provider = Minecraft.getInstance().level.registryAccess();
        });
    }

    private static class Group
    {
        private final Set<Item> items;
        private String name;
        public Group(Set<Item> items)
        {
            this.items = items;
            this.name = null;
        }

        public String name() {
            if (name == null) {
                name = guessName();
            }
            return name;
        }

        private String guessName()
        {
            var stackName = new ItemStack(
                    items.stream()
                        .min(Comparator.comparing(
                                (Item item) -> getId(item).startsWith("minecraft:") == false)
                                .thenComparingInt(item -> getId(item).length()))
                        .get())
                .getDisplayName();
            var strippedName = COLORS.matcher(stackName.getString())
                .replaceAll("")
                .trim();
            return strippedName
                .replaceAll("\\W+", "_");
        }
    }

    /** gets called after EMI has finishes indexing but before REMI reloads*/
    public static void generate()
    {
        if (dumpIds.get()) dump();

        try {
            // a group is a set of items which will be baked into the remi file
            List<Group> groups = new ArrayList<>(inStableOrder(getDyeGroups(recipes, provider)));

            if(groupByShape.get()) {
                groups.addAll(inStableOrder(groupAllByShape(recipes, provider)));
            } else {
                groups.addAll(inStableOrder(groupAllByMaterial(recipes, provider)));
            }

            groups.addAll(inStableOrder(getVariants()));
            groups.removeIf(group -> suppressedGroups.get().contains(group.name()));

            skipBlocks(groups);
            groups.removeIf(group -> group.items.size() < 2);

            writeGroups(FMLPaths.CONFIGDIR.get().resolve("remi/stack_groups/autogroups"), groups);
        } catch (Exception e) {
            // if we didn't catch this it would crash jei which would be kind of rude
            LOGGER.error("could not generate stack groups", e);
        }
    }

    private static List<Group> inStableOrder(Collection<Group> groups)
    {
         return groups.stream()
             .sorted(Comparator.comparing((Group group) ->
                 group.items.stream().map(AutoGroups::getId).sorted().collect(Collectors.joining(","))))
             .toList();
    }

    static Set<Item> getItemsMatchingTag(String tagId) { // without the leading '#'
        var tag = TagKey.create(Registries.ITEM, ResourceLocation.parse(tagId));
        return StreamSupport.stream(BuiltInRegistries.ITEM.getTagOrEmpty(tag).spliterator(), false)
            .map(Holder::value)
            .collect(Collectors.toSet());
    }

    static Set<Item> getItemsMatchingRegex(String regex) {
        var pattern = Pattern.compile(regex);
        return BuiltInRegistries.ITEM.stream()
            .filter(item -> pattern.matcher(getId(item)).matches())
            .collect(Collectors.toSet());
    }

    // leave each matching block out of the first n groups that include it
    private static void skipBlocks(List<Group> groups)
    {
        Map<Set<Item>, Integer> skips = new LinkedHashMap<>(); // items a selector matches -> skips it has left
        for(var entry : skippedBlocks.get()) {
            var eq = entry.lastIndexOf('=');
            var n = Integer.parseInt(entry.substring(eq+1));
            var selector = entry.substring(0, eq);
            Set<Item> matches;
            if(selector.startsWith("#")) { // tag
                matches = getItemsMatchingTag(selector.substring(1));
            } else {
                matches = getItemsMatchingRegex(selector);
            }
            skips.merge(matches, n, Integer::sum);
        }

        // now that the thing is populated we need to actually use it
        // each group we come across, if there's a skip that applies to that group,
        // then remove the first item the skip applies to and decrement it by 1
        for (var group : groups) {
            for(var skip : skips.entrySet()) {
                var confirmedSkips = new HashSet<Item>();
                for (var item : group.items.stream().sorted(Comparator.comparing(AutoGroups::getId)).toList()) {
                    if(skip.getKey().contains(item) && confirmedSkips.size() < skip.getValue()) {
                        confirmedSkips.add(item);
                    }
                }
                skips.put(skip.getKey(), skip.getValue() - confirmedSkips.size());
                group.items.removeAll(confirmedSkips);
            }
        }
    }

    // a dyedPair is a base block (the thing that gets dyed) and the result block
    // we want to put all the base blocks and result blocks for a given group in the same group
    // how do we know what forms "a given group"?
    // they're in the same group if one can be dyed into the other
    // returns a stream of Item[] where each array has two elements.
    //      the first element is the "base item" for the recipe
    //      the second element is the "result" of the recipe
    private static Stream<Item[]> getDyeRecipeComponents(
        RecipeHolder<CraftingRecipe> holder,
        HolderLookup.Provider registries
    ) {
        List<ItemStack[]> filledSlots = holder.value()
            .getIngredients().stream()
            .map(Ingredient::getItems)
            .filter(stacks -> stacks.length > 0)
            .toList();

        // what slots belong to dyes
        var dyeSlots = filledSlots.stream()
            .filter(slot -> { // find all dyes
                for(var stack : slot) {
                    if(stack.is(Tags.Items.DYES) == false) {
                        return false;
                    }
                }
                return true;
            });

        // what slots don't belong to dyes
        var baseItemSlots = filledSlots.stream()
            .filter(slot -> { // find all non-dyes
                for (var stack : slot) {
                    if(stack.is(Tags.Items.DYES)) {
                        return false;
                    }
                }
                return true;
            })
            .map(slot -> Arrays.stream(slot)
                .map(ItemStack::getItem)
                .collect(Collectors.toSet()))
            .toList(); // we end up with a List<Set<Item>>
            // where the list entries = the slots
            // and the sets = the options for that slot

        Item recipeOutput = holder.value().getResultItem(registries).getItem();

        // a dyeing recipe is one dye plus one base item (or base item tag)
        if (dyeSlots.count() != 1 || baseItemSlots.size() != 1 || !(recipeOutput instanceof BlockItem)) {
            return Stream.of();
        }

        var baseItemOptions = baseItemSlots.getFirst();

        // finally, construct a pair of baseItem -> output for each of those options
        return baseItemOptions.stream()
            .filter(baseItem -> baseItem instanceof BlockItem && baseItem != recipeOutput)
            .map(baseItem -> new Item[] { baseItem, recipeOutput });
    }

    final static Pattern COLORS = Pattern.compile(
        "\\b(white|orange|magenta|light.?blue|yellow|lime|pink|light.?gray|gray|cyan|purple|blue|brown|green|red|black)\\b",
        Pattern.CASE_INSENSITIVE
    );

    private static Set<Group> getDyeGroups(RecipeManager recipes, HolderLookup.Provider registries)
    {
        var dyedPairs = recipes.getAllRecipesFor(RecipeType.CRAFTING).stream()
            .flatMap(holder -> getDyeRecipeComponents(holder, registries))
            .collect(Collectors.toSet());

        // now for each of those imputs and outputs, get the block id and pair it to the group it's in
        // so this map will contain stuff like
        // {
        //      green_glass -> { red_glass, white_glass, green_glass, ... }
        //      white_glass -> { red_glass, white_class, green_glass, ... }
        //      ...
        // }
        // we're going to take those groups and deduplicate them and then we'll have our groups!
        Map<Item, Group> masterList = new HashMap<>();
        // now we assemble one group at a time
        for (Item[] pair : dyedPairs) {
            var groupItems = new HashSet<>(Arrays.asList(pair));
            Group group = new Group(groupItems);
            // say our recipe is glass+dye = dyed glass
            // first look up the group for glass (pair[0], the base item)
            if(masterList.containsKey(pair[0])) {
                group.items.addAll(masterList.get(pair[0]).items);
            }
            // add all of that group to our temp
            // then look up the group for dyed glass (pair[1], the result)
            // and also add all of *that* group to our temp
            if(masterList.containsKey(pair[1])) {
                group.items.addAll(masterList.get(pair[1]).items);
            }
            // now that we've combined those two groups, we're going to go back
            // and re-sync all the keys so that they point to the new combined group
            // because remember this map is item -> group_containing_item
            // so when we add a new item to group_containing_item, we have to go back and update
            // the map so that it points to that group too.
            for (Item member : group.items) {
                masterList.put(member, group);
            }
        }
        return new HashSet<>(masterList.values());
    }

    // group by shape:
    //   if it's a stonecutter recipe, try to find the matching crafting table recipe
    //   then, see if there's a wood recipe in the same shape with the corresponding output
    //   if so, also add that
    static List<Group> groupAllByShape(
        RecipeManager manager,
        HolderLookup.Provider registries
    ) {
        // for each stonecutting recipe,
        //      find the crafting recipe with the same output
        //      then find all stonecutting recipes with the same pattern but different materials
        // so, group stonecutting recipes by output
        // outputs that a stonecutter can make; we only group crafting recipes
        // whose output is also cuttable
        var cutterOutputs = manager.getAllRecipesFor(RecipeType.STONECUTTING).stream()
           .map(recipe -> recipe.value().getResultItem(registries).getItem())
           .collect(Collectors.toSet());

        Map<String, Group> shapes = new HashMap<>();
        for (RecipeHolder<CraftingRecipe> holder : manager.getAllRecipesFor(RecipeType.CRAFTING)) {
            var recipe = holder.value();
            if(recipe.getIngredients().size() > 1) {
                Item output = recipe.getResultItem(registries)
                    .getItem();
                if (cutterOutputs.contains(output)) {
                    String shape = shapeOf(holder.value());
                    if(shape.isEmpty() == false) {
                        var group = shapes.computeIfAbsent(shape, k -> new Group(new HashSet<>(Set.of(output))));
                        group.items.add(output);
                    }
                }
            }
        }
        return shapes.values().stream()
            .filter(g -> g.items.size() > 2)   // one material isn't a group
            .toList();
    }

    // given a recipe, compute its "shape".
    // we don't actually care what is in each slot, just whether it's something or empty.
    // i.e. go from 3x3 to 1x9, 0 if a slot is empty, else 1.
    // e.g. "111010010" (pickaxe)
    // if the string is 9 long we know it's shaped
    // if it's 1 long we know it's shapeless.
    //      in a shapeless recipe instead of a binary string,
    //      it's a single digit count of the number of ingredients (nonempty slots)
    static String shapeOf(CraftingRecipe precipe)
    {
        StringBuilder layout = new StringBuilder();
        if(precipe instanceof ShapelessRecipe recipe) {
            return String.valueOf(recipe.getIngredients().size());
        } else if(precipe instanceof ShapedRecipe recipe){
            var ingrs = recipe.getIngredients();
            var padding = "000";
            for (int i = 0; i < ingrs.size(); i++) {
                layout.append(ingrs.get(i).isEmpty() ? '0' : '1');
                boolean endOfRow = (i + 1) % recipe.getWidth() == 0;
                if (endOfRow) layout.append(padding.substring(recipe.getWidth()));
            }
        }

        return layout.toString();
    }

    /* format: kind, ID, display name */
    static void dump()
    {
        List<String> lines = new ArrayList<>();
        for (EmiStack stack : EmiApi.getIndexStacks()) {
            ResourceLocation id = stack.getId();
            lines.add(stack.getClass().getSimpleName() + "\t" + getId(id)
                + "\t" + stack.getName().getString());
        }
        try {
            Files.write(FMLPaths.GAMEDIR.get().resolve("logs/autogroups_ids.txt"), lines);
        } catch (IOException e) {
            LOGGER.error("could not dump ids", e);
        }
    }

    static String getId(Item item)
    {
        return getId(BuiltInRegistries.ITEM.getKey(item));
    }

    static String getId(ResourceLocation rl)
    {
        return rl.getNamespace() + ":" + rl.getPath();
    }

    // group by material:
    //   anything the stonecutter can make from an item goes in that item's group
    //   wood can't be cut, so also check the crafting table:
    //   if a recipe uses only one kind of block, and has the same shape as the recipe
    //   for something cuttable, then its output goes in that block's group too
    static List<Group> groupAllByMaterial(
        RecipeManager manager,
        HolderLookup.Provider registries
    ) {
        // material -> { material, stairs, slab, ... }
        Map<Item, Group> materials = new HashMap<>();
        // outputs that a stonecutter can make; we need these to know which shapes count
        Set<Item> cutterOutputs = new HashSet<>();

        // populate cutterOutputs and materials
        for (RecipeHolder<StonecutterRecipe> holder : manager.getAllRecipesFor(RecipeType.STONECUTTING)) {
            Item output = holder.value().getResultItem(registries).getItem();
            cutterOutputs.add(output);
            for (Ingredient ingredient : holder.value().getIngredients()) {
                for (ItemStack stack : ingredient.getItems()) { // this should only be one item but we'll let jit decide
                    materials.computeIfAbsent(stack.getItem(), k -> new Group(new HashSet<>(Set.of(k))))
                        .items.add(output);
                }
            }
        }

        // for wood we need to do it the hard way because there's no stonecutter
        var craftingRecipes = manager.getAllRecipesFor(RecipeType.CRAFTING);

        // the shapes of stairs, slabs, walls, etc
        var cuttableShapes = craftingRecipes.stream()
            .filter(holder -> // find recipes that produce something also produced by a stonecutter
                cutterOutputs.contains(
                    holder.value().getResultItem(registries).getItem()))
            .map(holder -> shapeOf(holder.value()))
            .filter(shape -> !shape.isEmpty())
            .collect(Collectors.toSet());

        for (RecipeHolder<CraftingRecipe> holder : craftingRecipes) {
            // every item that can go in any slot
            var inputs = holder.value()
                .getIngredients().stream()
                .flatMap(ingredient -> Arrays.stream(ingredient.getItems()))
                .map(ItemStack::getItem)
                .collect(Collectors.toSet());
            // stairs and slabs and etc are always crafted with howevermany of a single item
            if(inputs.size() == 1) {
                Item material = inputs.iterator().next();
                if (material instanceof BlockItem) { // also the material has to be a block like planks
                    Item recipeOutput = holder.value()
                        .getResultItem(registries)
                        .getItem();

                    // result has to be placeable and the recipe has to have the same shape as a stonecutter recipe
                    if (recipeOutput instanceof BlockItem
                        && cuttableShapes.contains(shapeOf(holder.value())))
                    {
                        // set material -> { ... recipeOutput ... }
                        // by which I mean add recipeOutput to the set that material maps to
                        materials.computeIfAbsent(material, k -> new Group(new HashSet<>(Set.of(k))))
                            .items.add(recipeOutput);
                    }
                }
            }
        }

        return materials.values().stream()
            .filter(g -> g.items.size() > 2)   // a material by itself isn't a group
            .toList();
    }

    // jei/emi entries that show up multiple times with different data values but the same item id, like minecraft:potion
    static List<Group> getVariants()
    {
        Map<Item, Integer> counts = new HashMap<>();
        for (EmiStack stack : EmiApi.getIndexStacks()) {
            if (stack.getItemStack().isEmpty()) continue;
            counts.merge(stack.getItemStack().getItem(), 1, Integer::sum);
        }
        return counts.entrySet().stream()
            .filter(entry -> entry.getValue() > 1)
            // set of 1 item because variants are all under the same item id
            .map(entry -> new Group(new HashSet<>(Set.of(entry.getKey()))))
            .toList();
    }

    static void writeGroups(Path dir, List<Group> groups)
        throws IOException
    {
        Files.createDirectories(dir);
        try (DirectoryStream<Path> old = Files.newDirectoryStream(dir, "*.json")) {
            for (Path p : old) {
                Files.delete(p); // we clear out old autogen groups each time we regenerate
            }
        }
        var gson = new Gson();
        int i = 0;
        for (Group group : groups) {
            // the items only become id strings here, when we serialize
            var contents = group.items.stream()
                .map(AutoGroups::getId)
                .sorted()
                .toList();
            var json = Map.of(
                "id", "autogroups:" + group.name() + i,
                "type", "remi:group",
                "priority", 2,
                "name", group.name(),
                "contents", contents
            );
            Files.writeString(dir.resolve(group.name() + i + ".json"), gson.toJson(json));
            i++;
        }
    }
}
