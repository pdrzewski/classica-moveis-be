package sptech.classicamoveis.Produto.service.impl;

import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.cache.annotation.CacheEvict;
import sptech.classicamoveis.Categoria.Categoria;
import sptech.classicamoveis.Categoria.repository.CategoriaRepository;
import sptech.classicamoveis.Estabelecimento.Estabelecimento;
import sptech.classicamoveis.Estabelecimento.repository.EstabelecimentoRepository;
import sptech.classicamoveis.Fornecedor.model.Fornecedor;
import sptech.classicamoveis.Fornecedor.repository.FornecedorRepository;
import sptech.classicamoveis.Movimentacao.Movimentacao;
import sptech.classicamoveis.Movimentacao.MovimentacaoRepository;
import sptech.classicamoveis.Movimentacao.service.EstoqueService;
import sptech.classicamoveis.Produto.dto.ProdutoEstoqueBaixoDTO;
import sptech.classicamoveis.Produto.dto.ProdutoRequestDTO;
import sptech.classicamoveis.Produto.dto.ProdutoResponseDTO;
import sptech.classicamoveis.Produto.exception.RecursoNaoEncontradoException;
import sptech.classicamoveis.Produto.mapper.ProdutoMapper;
import sptech.classicamoveis.Produto.model.Produto;
import sptech.classicamoveis.Produto.repository.ProdutoRepository;
import sptech.classicamoveis.Produto.service.ProdutoService;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Transactional
public class ProdutoServiceImpl implements ProdutoService {

    private final ProdutoRepository produtoRepository;
    private final FornecedorRepository fornecedorRepository;
    private final CategoriaRepository categoriaRepository;
    private final MovimentacaoRepository movimentacaoRepository;
    private final ProdutoMapper produtoMapper;
    private final EstoqueService estoqueService;
    private final EstabelecimentoRepository estabelecimentoRepository;

    private static final Logger logger = LoggerFactory.getLogger(ProdutoServiceImpl.class);

    @Override
    @Transactional(readOnly = true)
    public List<ProdutoResponseDTO> listarTodos() {
        return produtoRepository.findAll().stream()
                .map(produtoMapper::toResponseDTO)
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProdutoResponseDTO> buscarPorTermo(String termo) {
        if (termo == null || termo.isBlank()) {
            return listarTodos();
        }

        Set<Produto> encontrados = new LinkedHashSet<>();

        // busca textual (nome, fornecedor, categoria, sku, codigoBarras, marca, unidadeMedida)
        encontrados.addAll(produtoRepository.searchByTerm(termo));

        // busca por inteiros (id, estoqueMinimo)
        try {
            Integer inteiro = Integer.valueOf(termo);
            encontrados.addAll(produtoRepository.findByIdEqualsOrEstoqueMinimoEquals(inteiro, inteiro));
        } catch (NumberFormatException ignored) {
        }

        // busca por valores numéricos (precoCusto, precoVenda)
        try {
            Double valor = Double.valueOf(termo.replace(',', '.'));
            encontrados.addAll(produtoRepository.findByPrecoCustoEqualsOrPrecoVendaEquals(valor, valor));
        } catch (NumberFormatException ignored) {
        }

        return encontrados.stream()
                .map(produtoMapper::toResponseDTO)
                .toList();
    }

    @Transactional(readOnly = true)
    @Override
    public List<ProdutoResponseDTO> buscarPorFornecedor(Long fornecedorId) {
        buscarFornecedorPorId(fornecedorId); // valida se o fornecedor existe
        return produtoRepository.findByFornecedorId(fornecedorId).stream()
                .map(produtoMapper::toResponseDTO)
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public ProdutoResponseDTO buscarPorId(Integer id) {
        return produtoMapper.toResponseDTO(buscarEntidadePorId(id));
    }

    @Override
    @CacheEvict(cacheNames = "estoque-produtos", allEntries = true)
    public ProdutoResponseDTO criar(ProdutoRequestDTO dto) {
        Fornecedor fornecedor = buscarFornecedorPorId(dto.fornecedorId());
        Categoria categoria = buscarCategoriaPorId(dto.categoriaId());
        Produto produto = produtoMapper.toEntity(dto, fornecedor, categoria);
        Produto salvo = produtoRepository.save(produto);

        return produtoMapper.toResponseDTO(salvo);
    }

    @Override
    @CacheEvict(cacheNames = "estoque-produtos", allEntries = true)
    public ProdutoResponseDTO atualizar(Integer id, ProdutoRequestDTO dto) {
        Produto produto = buscarEntidadePorId(id);
        Fornecedor fornecedor = buscarFornecedorPorId(dto.fornecedorId());
        Categoria categoria = buscarCategoriaPorId(dto.categoriaId());
        produtoMapper.preencherEntidade(produto, dto, fornecedor, categoria);
        return produtoMapper.toResponseDTO(produtoRepository.save(produto));
    }

    @Override
    @CacheEvict(cacheNames = "estoque-produtos", allEntries = true)
    public void deletar(Integer id) {
        produtoRepository.delete(buscarEntidadePorId(id));
    }

    @Override
    @Transactional(readOnly = true)
    public List<Movimentacao> listarTodasMovimentacoes() {
        return movimentacaoRepository.findAll();
    }

    @Override
    @Transactional(readOnly = true)
    public List<ProdutoEstoqueBaixoDTO> listarProdutosAbaixoDoEstoqueMinimo() {
        Estabelecimento matriz = estabelecimentoRepository
                .findFirstByNomeContainingIgnoreCase("matriz")
                .orElseThrow(() -> new RecursoNaoEncontradoException(
                        "Estabelecimento da matriz não encontrado. Cadastre a matriz com 'Matriz' no nome."
                ));

        List<ProdutoEstoqueBaixoDTO> produtosAbaixoDoMinimo = new ArrayList<>();

        for (Produto produto : produtoRepository.findAll()) {
            long estoqueAtual = estoqueService.calcularSaldoProduto(
                    matriz.getId(),
                    produto.getId()
            );

            if (estoqueAtual <= produto.getEstoqueMinimo()) {
                produtosAbaixoDoMinimo.add(
                        new ProdutoEstoqueBaixoDTO(
                                produtoMapper.toResponseDTO(produto),
                                estoqueAtual
                        )
                );
            }
        }

        return produtosAbaixoDoMinimo;
    }

    private Produto buscarEntidadePorId(Integer id) {
        return produtoRepository.findById(id)
                .orElseThrow(() -> new RecursoNaoEncontradoException("Produto não encontrado com id: " + id));
    }

    private Fornecedor buscarFornecedorPorId(Long id) {
        return fornecedorRepository.findById(id)
                .orElseThrow(() -> new RecursoNaoEncontradoException("Fornecedor não encontrado com id: " + id));
    }

    private Categoria buscarCategoriaPorId(Integer id) {
        return categoriaRepository.findById(id)
                .orElseThrow(() -> new RecursoNaoEncontradoException("Categoria não encontrada com id: " + id));
    }
}