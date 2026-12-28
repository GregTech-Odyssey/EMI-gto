package dev.emi.emi.search;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.LanguageManager;
import net.minecraft.server.packs.repository.PackRepository;

import dev.emi.emi.TestBootstrap;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.registry.EmiStackList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

class EmiSearchTest {
    @BeforeAll
    static void bootstrap() {
        TestBootstrap.init();
    }

    @Test
    void disconnectWhileReadingSearchKeyCannotRepublishAnEmptyIndex() {
        var client = mock(Minecraft.class);
        var language = mock(LanguageManager.class);
        var packs = mock(PackRepository.class);
        when(client.getLanguageManager()).thenReturn(language);
        when(client.getResourcePackRepository()).thenReturn(packs);
        var previous = EmiStackList.stacks;
        var source = new ObjectArrayList<EmiStack>();

        try (var minecraft = mockStatic(Minecraft.class)) {
            minecraft.when(Minecraft::getInstance).thenReturn(client);
            EmiSearch.clear();
            EmiStackList.stacks = source;
            when(language.getSelected()).thenAnswer(call -> {
                EmiStackList.stacks = List.of();
                EmiSearch.clear();
                return "en_us";
            });
            EmiSearch.bakeSearch(source);

            assertFalse(EmiSearch.searchBaked);
            assertNull(EmiSearch.bakedStacks);
            assertNull(EmiSearch.names);
            assertNull(EmiSearch.aliases);

            var next = new ObjectArrayList<EmiStack>();
            EmiStackList.stacks = next;
            doReturn("en_us").when(language).getSelected();
            EmiSearch.bakeSearch(next);
            assertTrue(EmiSearch.searchBaked);
            assertNotNull(EmiSearch.names);
            assertNotNull(EmiSearch.bakedStacks);
        } finally {
            EmiStackList.stacks = previous;
            EmiSearch.clear();
        }
    }
}
