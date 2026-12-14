package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.List;
import javax.xml.namespace.QName;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Path;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Segment;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Model;

record XsdSubtreeCopy(int inputDepth, int outputDepth, List<Assign> fields) {

    static XsdSubtreeCopy bind(Assign assign, Path input, Model source, List<QName> from,
                               Model target, List<QName> to) {
        var incoming = descendants(source, from);
        var outgoing = descendants(target, to);
        if (incoming.isEmpty() || !incoming.equals(outgoing)) {
            throw new IllegalArgumentException(
                    "ESQL %d:%d: Subtree copy requires identical relative QName paths in sequence order: %s -> %s"
                            .formatted(assign.position().line(), assign.position().column(), from, to));
        }
        var fields = new ArrayList<Assign>();
        for (var suffix : incoming) {
            var value = new Read(append(input, suffix));
            fields.add(new Assign(assign.position(), append(assign.target(), suffix), value));
        }
        return new XsdSubtreeCopy(from.size() - 1, to.size() - 1, List.copyOf(fields));
    }

    private static List<List<QName>> descendants(Model model, List<QName> prefix) {
        return model.fields().keySet().stream()
                .filter(path -> path.size() > prefix.size() && path.subList(0, prefix.size()).equals(prefix))
                .map(path -> path.subList(prefix.size(), path.size()))
                .toList();
    }

    private static Path append(Path path, List<QName> suffix) {
        var segments = new ArrayList<>(path.segments());
        suffix.forEach(name -> segments.add(new Segment(name.getNamespaceURI(), name.getLocalPart())));
        return new Path(path.root(), segments);
    }
}
